import {DatabaseSync} from 'node:sqlite'
import {merge,parse,hash,date} from './merge.mjs'

export class Invalid extends Error {}
export class Store {
  constructor(path,asOf='2026-12-11'){
    this.asOf=asOf
    date(asOf)
    this.db=new DatabaseSync(path)
    this.db.exec(`
      PRAGMA journal_mode=WAL;
      PRAGMA busy_timeout=3000;
      CREATE TABLE IF NOT EXISTS events(
        tenant TEXT, kind TEXT, digest TEXT, payload TEXT NOT NULL,
        PRIMARY KEY(tenant,kind,digest)) WITHOUT ROWID;
      CREATE TABLE IF NOT EXISTS imports(
        tenant TEXT PRIMARY KEY, last_ingest TEXT NOT NULL);
    `)
    this.cache=new Map()
  }
  ingest(tenant,body,claims=false){
    if(!Array.isArray(body?.data)||body.data.length>1000) throw new Invalid()
    const kind=claims?'claim':'member'
    const values=[],invalid=[]
    for(const [i,r] of body.data.entries()){
      try{
        const json=JSON.stringify(parse(r,body.snapshot_date,this.asOf,claims))
        values.push([hash(json),json])
      }catch{invalid.push(i)}
    }
    if(invalid.length) throw new Invalid('invalid_rows',{cause:invalid})
    let inserted=0
    this.db.exec('BEGIN IMMEDIATE')
    try{
      const put=this.db.prepare('INSERT INTO events VALUES(?,?,?,?) ON CONFLICT DO NOTHING')
      for(const [digest,json] of values) inserted+=put.run(tenant,kind,digest,json).changes
      this.db.prepare('INSERT OR REPLACE INTO imports VALUES(?,?)').run(tenant,new Date().toISOString())
      this.db.exec('COMMIT')
    }catch(e){this.db.exec('ROLLBACK');throw e}
    if(inserted) this.cache.delete(tenant)
    return {inserted,duplicates:values.length-inserted}
  }
  view(tenant){
    if(!this.cache.has(tenant)){
      const rows=this.db.prepare("SELECT digest,payload FROM events WHERE tenant=? AND kind='member'")
        .all(tenant).map(x=>({...JSON.parse(x.payload),digest:x.digest}))
      const people=merge(rows,this.asOf)
      const lookup=new Map()
      for(const p of people) for(const k of p.aliases) lookup.set(k,p)
      this.cache.set(tenant,{people,lookup,events:rows.length})
    }
    return this.cache.get(tenant)
  }
  status(tenant){
    const {people,events,lookup}=this.view(tenant)
    return {as_of:this.asOf,member_events:events,source_keys:lookup.size,golden:people.length,
      suppressed:people.filter(p=>!p.can_contact).length,
      actionable:people.filter(p=>p.can_contact&&p.open_gaps.length).length,
      claims:this.db.prepare("SELECT count(*) n FROM events WHERE tenant=? AND kind='claim'").get(tenant).n,
      last_ingest:this.db.prepare('SELECT last_ingest FROM imports WHERE tenant=?').get(tenant)?.last_ingest??null}
  }
}
