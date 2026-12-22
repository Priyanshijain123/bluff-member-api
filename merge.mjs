import {createHash} from 'node:crypto'

export const hash = s => createHash('sha256').update(s).digest('hex')
export const day = 86400000
const risk = new Map([['Low',1],['Moderate',2],['High',3],['Very High',4]])
const alias = new Map([['stan','stanley'],['pat','patricia'],['walt','walter']])
export const norm = s => s.trim().normalize('NFC').toLowerCase()
const digits = s => s.replace(/\D/g,'').replace(/^1(?=\d{10}$)/,'')
const valid = b => { if (!b) throw new Error('invalid row') }
export function date(s){
  valid(typeof s==='string' && /^\d{4}-\d\d-\d\d$/.test(s) &&
    new Date(s).toISOString().slice(0,10)===s)
  return Date.parse(s)
}
function instant(s){
  valid(typeof s==='string' && /T([01]\d|2[0-3]):\d\d:\d\d(\.\d+)?(Z|[+-]\d\d:\d\d)$/.test(s))
  date(s.slice(0,10))
  return new Date(s).toISOString()
}
export function parse(r,snapshot,asOf,claims){
  valid(/^SYN-M-\d+$/.test(r.member_key) && typeof r.member_key==='string')
  if(claims){
    valid(typeof r.code==='string' && r.code.trim())
    date(r.service_date); date(r.received_date)
    return {member_key:r.member_key,code:r.code,service_date:r.service_date,received_date:r.received_date}
  }
  const end=date(asOf)+day
  const event=r.event_at==null ? new Date(date(snapshot)).toISOString() : instant(r.event_at)
  const p=r.contact_prefs
  valid([p.phone,p.sms,p.do_not_contact].every(x=>typeof x==='boolean'))
  valid(['first_name','last_name','sex','phone','care_manager','preferred_language']
    .every(k=>typeof r[k]==='string' && r[k].trim() && r[k].length<=150))
  valid(Number.isInteger(r.birth_year) && r.birth_year>=1800 && r.birth_year<=+asOf.slice(0,4))
  valid(risk.has(r.risk_level) && Array.isArray(r.open_gaps) &&
    r.open_gaps.every(g=>['COL-E','BCS-E','EED'].includes(g)))
  if(r.deceased_date!==null) date(r.deceased_date)
  if(r.next_appointment_date!=null) date(r.next_appointment_date)
  valid(r.last_contact_outcome==null || typeof r.last_contact_outcome==='string')
  let contact=null, issue=null
  if(r.last_contact_at!=null){
    try {
      contact=instant(r.last_contact_at)
      if(Date.parse(contact)>=end){issue='future_contact';contact=null}
    } catch {issue='invalid_contact'}
  }
  return {member_key:r.member_key,first_name:r.first_name,last_name:r.last_name,
    birth_year:r.birth_year,sex:r.sex,phone:digits(r.phone),preferred_language:r.preferred_language,
    care_manager:r.care_manager,risk_level:r.risk_level,open_gaps:[...new Set(r.open_gaps)].sort(),
    contact_prefs:{phone:p.phone,sms:p.sms,do_not_contact:p.do_not_contact},
    deceased_date:r.deceased_date,next_appointment_date:r.next_appointment_date??null,
    event_at:event,last_contact_at:contact,last_contact_outcome:contact?r.last_contact_outcome:null,issue}
}
const block = r=>JSON.stringify([norm(r.last_name),r.birth_year,r.phone])
const identity = r=>[alias.get(norm(r.first_name))??norm(r.first_name),r.sex].join('|')
const keys = rows=>[...new Set(rows.map(x=>x.member_key))].sort()
const differs = (rows,f)=>new Set(rows.map(f)).size>1
export function merge(rows,asOf){
  const today=date(asOf), results=[]
  const byKey=Map.groupBy(rows,r=>r.member_key)
  const blocks=Map.groupBy(rows,block)
  const conflicts=new Set()
  for(const group of byKey.values()){
    if(differs(group,block)||differs(group,identity)) conflicts.add(group[0].member_key)
  }
  for(const g of blocks.values()){
    if(differs(g,identity)||!/^\d{10}$/.test(g[0].phone)||g.some(r=>conflicts.has(r.member_key))){
      for(const k of keys(g)) conflicts.add(k)
    }
  }
  const groups=Map.groupBy(rows,r=>conflicts.has(r.member_key)?r.member_key:block(r))
  for(const group of groups.values()){
    const ids=keys(group)
    const history=group.slice().sort((a,b)=>b.event_at.localeCompare(a.event_at)||a.digest.localeCompare(b.digest))
    const usable=history.filter(x=>Date.parse(x.event_at)<today+day)
    const best=usable[0]??history[0]
    const tied=usable.filter(x=>x.event_at===best.event_at)
    const contact=usable.filter(x=>x.last_contact_at).sort((a,b)=>b.last_contact_at.localeCompare(a.last_contact_at))[0]
    const death=history.find(x=>x.deceased_date)?.deceased_date??null
    const dnc=history.some(x=>x.contact_prefs.do_not_contact)
    const reasons=[]
    if(dnc) reasons.push('opt_out')
    if(death) reasons.push('deceased')
    if(conflicts.has(ids[0])) reasons.push('identity_review')
    if(usable.length!==history.length) reasons.push('future_event')
    if(differs(tied,x=>JSON.stringify(x.open_gaps))) reasons.push('gap_conflict')
    if(!best.contact_prefs.phone || tied.some(x=>!x.contact_prefs.phone)) reasons.push('phone_disabled')
    if(contact?.last_contact_outcome==='wrong_number') reasons.push('wrong_number')
    const days=contact?Math.floor((today-date(contact.last_contact_at.slice(0,10)))/day):365
    const appts=tied.map(x=>x.next_appointment_date).filter(x=>x && date(x)>=today).sort()
    const {digest,issue,...fields}=best
    results.push({...fields,id:ids[0],aliases:ids,deceased_date:death,
      contact_prefs:{...best.contact_prefs,do_not_contact:dnc},
      last_contact_at:contact?.last_contact_at??null,last_contact_outcome:contact?.last_contact_outcome??null,
      warnings:[...new Set(history.map(x=>x.issue).filter(Boolean))].sort(),
      next_appointment_date:appts[0]??null,deprioritised:!!appts.length && date(appts[0])<=today+14*day,
      can_contact:!reasons.length,reasons,staleness_days:days,
      score:days*risk.get(best.risk_level)*best.open_gaps.length})
  }
  return results.sort((a,b)=>Number(a.deprioritised)-Number(b.deprioritised)||b.score-a.score||a.id.localeCompare(b.id))
}
