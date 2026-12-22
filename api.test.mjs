import test from 'node:test'
import assert from 'node:assert/strict'
import {Store,Invalid} from './store.mjs'
import {api} from './server.mjs'
import {once} from 'node:events'
import {mkdtempSync,rmSync} from 'node:fs'
import {join} from 'node:path'
import {tmpdir} from 'node:os'

const row={member_key:'SYN-M-001',first_name:'Stan',last_name:'Example',sex:'M',
  phone:'202-555-0101',birth_year:1970,care_manager:'Example A',preferred_language:'en',
  open_gaps:['EED'],risk_level:'High',deceased_date:null,last_contact_at:'2026-12-01T00:00:00Z',
  contact_prefs:{phone:true,sms:false,do_not_contact:false}}
const other={...row,member_key:'SYN-M-002',first_name:'Stanley'}
const page=(...data)=>({data,snapshot_date:'2026-12-11'})
function golden(...rows){
  const s=new Store(':memory:')
  s.ingest('a',page(...rows))
  const view=s.view('a')
  s.db.close()
  return view.people
}
test('late events preserve restrictions and newest gap state',()=>{
  const old={...row,event_at:'2026-12-09T20:00:00-05:00',deceased_date:'2026-12-01',
    contact_prefs:{...row.contact_prefs,do_not_contact:true}}
  const newer={...other,event_at:'2026-12-10T01:01:00Z',open_gaps:[]}
  const [p]=golden(newer,old)
  assert.deepEqual(golden(old,newer),[p])
  assert.deepEqual(p.open_gaps,[])
  assert.deepEqual(p.reasons,['opt_out','deceased'])
  assert.equal(p.can_contact,false)
  assert.equal(p.aliases.length,2)
})
test('ties are deterministic and conflicting gaps held',()=>{
  const conflict={...other,open_gaps:[]}
  assert.deepEqual(golden(row,conflict),golden(conflict,row))
  assert.equal(golden(row,conflict)[0].can_contact,false)
})
test('household collision keeps separate identities on hold',()=>{
  const a=golden(row,{...other,first_name:'John'})
  assert.equal(a.length,2)
  assert.ok(a.every(p=>!p.can_contact))
})
test('risk x gap count x UTC days and appointment boundary',()=>{
  const high={...other,phone:'2025550102',last_contact_at:'2026-11-30T19:00:00-05:00',open_gaps:['EED','COL-E']}
  assert.deepEqual(golden(row,high).map(p=>p.score),[60,30])
  assert.deepEqual(golden(row,{...high,next_appointment_date:'2026-12-25'}).map(p=>p.score),[30,60])
  assert.equal(golden({...high,next_appointment_date:'2026-12-26'})[0].deprioritised,false)
})
test('future contact cannot erase a known contact',()=>{
  const [p]=golden(row,{...other,last_contact_at:'2026-12-11T22:00:00-06:00'})
  assert.equal(p.staleness_days,10)
  assert.deepEqual(p.warnings,['future_contact'])
})
test('atomic rejection and durable replay',t=>{
  const dir=mkdtempSync(join(tmpdir(),'bluff-'))
  const path=join(dir,'test.sqlite')
  let s=new Store(path)
  t.after(()=>{s.db.close();rmSync(dir,{recursive:true})})
  assert.throws(()=>s.ingest('a',page(row,{})),Invalid)
  assert.equal(s.status('a').golden,0)
  s.ingest('a',page(row,other))
  s.db.close()
  s=new Store(path)
  assert.equal(s.ingest('a',page(other,row)).inserted,0)
  assert.equal(s.status('a').golden,1)
})
test('HTTP auth, tenant isolation, alias lookup and safe priority',async t=>{
  const store=new Store(':memory:')
  const server=api(store,{a:'a'.repeat(32),b:'b'.repeat(32)}).listen(0,'127.0.0.1')
  await once(server,'listening')
  t.after(()=>server.close(()=>store.db.close()))
  async function call(path,b,key='a',status=200){
    const r=await fetch('http://127.0.0.1:'+server.address().port+path,{
      method:b?'POST':'GET',headers:{authorization:'Bearer '+key.repeat(32),'content-type':'application/json'},
      body:b?JSON.stringify(b):undefined})
    assert.equal(r.status,status)
    return r.json()
  }
  await call('/health');await call('/ready');await call('/status',null,'x',401)
  await call('/v1/ingest/members',page(row,other,{...row,member_key:'SYN-M-003',phone:'2025550103',deceased_date:'2026-12-01'}))
  await call('/v1/lookup',{id:row.member_key},'b',404)
  assert.equal((await call('/status',null,'b')).golden,0)
  assert.equal((await call('/v1/lookup',{id:other.member_key})).id,row.member_key)
  assert.equal((await call('/v1/search',{q:'example'})).total,2)
  assert.equal((await call('/v1/priority',{care_manager:'Example A'})).total,1)
  assert.equal((await call('/v1/priority',{care_manager:'Example B'})).total,0)
  await call('/v1/priority',{},'a',422)
})

