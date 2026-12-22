import {createServer} from 'node:http'
import {pathToFileURL} from 'node:url'
import {Store,Invalid} from './store.mjs'
import {norm,hash} from './merge.mjs'

export function api(store,tokens){
  const tenants=new Map()
  for(const [tenant,key] of Object.entries(tokens)){
    if(!tenant||typeof key!=='string'||key.length<32||tenants.has(hash(key))) throw Error('Invalid API key configuration')
    tenants.set(hash(key),tenant)
  }
  if(!tenants.size) throw Error('Missing tenant keys')
  return createServer({requestTimeout:15000,headersTimeout:10000},async(req,res)=>{
    const send=(status,value)=>{
      res.writeHead(status,{'content-type':'application/json','cache-control':'no-store','x-content-type-options':'nosniff'})
      res.end(JSON.stringify(value))
      console.log(JSON.stringify({time:new Date().toISOString(),event:'http',status}))
    }
    try{
      const path=req.url
      if(req.method==='GET'&&path==='/health') return send(200,{healthy:true})
      if(req.method==='GET'&&path==='/ready'){
        store.db.prepare('SELECT 1 FROM events LIMIT 1').get()
        return send(200,{ready:true})
      }
      const auth=req.headers.authorization??''
      const tenant=auth.startsWith('Bearer ')&&tenants.get(hash(auth.slice(7)))
      if(!tenant) return send(401,{error:'unauthorized'})
      if(req.method==='GET'&&path==='/status') return send(200,store.status(tenant))
      if(req.method==='GET'&&path==='/metrics'){
        const stats=store.status(tenant)
        res.writeHead(200,{'content-type':'text/plain; version=0.0.4','cache-control':'no-store'})
        return res.end(Object.entries(stats).filter(([,v])=>typeof v==='number')
          .map(([k,v])=>'bluff_'+k+' '+v+'\n').join(''))
      }
      if(req.method!=='POST'||!['/v1/ingest/members','/v1/ingest/claims','/v1/lookup','/v1/search','/v1/priority'].includes(path))
        return send(404,{error:'unknown_route'})
      if(req.headers['content-type']?.split(';')[0]!=='application/json') return send(415,{error:'json_required'})
      const chunks=[]
      let bytes=0
      for await(const chunk of req){
        if((bytes+=chunk.length)>2097152) return send(413,{error:'page_too_large'})
        chunks.push(chunk)
      }
      let b
      try{b=JSON.parse(Buffer.concat(chunks))}catch{throw new Invalid()}
      if(!b||typeof b!=='object'||Array.isArray(b)) throw new Invalid()
      if(path.startsWith('/v1/ingest/')) return send(200,store.ingest(tenant,b,path.endsWith('/claims')))
      const {people,lookup}=store.view(tenant)
      if(path==='/v1/lookup'){
        const member=lookup.get(b.id)
        return member?send(200,member):send(404,{error:'missing'})
      }
      const {limit=50,offset=0,care_manager='',q=''}=b
      if(!Number.isSafeInteger(limit)||limit<1||limit>100||!Number.isSafeInteger(offset)||offset<0||
        typeof care_manager!=='string'||typeof q!=='string'||q.length>150||care_manager.length>150) throw new Invalid()
      const priority=path==='/v1/priority'
      const manager=norm(care_manager),term=norm(q)
      if(priority&&!manager) throw new Invalid()
      const matches=people.filter(p=>
        (!priority||(p.can_contact&&p.open_gaps.length))&&
        (!manager||norm(p.care_manager)===manager)&&
        (!term||norm([p.first_name,p.last_name,p.phone,...p.aliases].join(' ')).includes(term)))
      return send(200,{total:matches.length,data:matches.slice(offset,offset+limit)})
    }catch(e){
      if(e instanceof Invalid) return send(422,{error:'invalid_request',indexes:e.cause})
      return send(503,{error:'unavailable'})
    }
  })
}

if(process.argv[1]&&import.meta.url===pathToFileURL(process.argv[1]).href){
  const store=new Store(process.env.DB_PATH??'members.sqlite',process.env.AS_OF)
  const server=api(store,JSON.parse(process.env.TENANT_KEYS??'{}'))
  server.listen(Number(process.env.PORT??8080),process.env.HOST??'127.0.0.1')
  for(const sig of ['SIGTERM','SIGINT']) process.once(sig,()=>server.close(()=>store.db.close()))
}

