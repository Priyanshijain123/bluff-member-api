import {readFile} from 'node:fs/promises'
import {join} from 'node:path'
const dir=process.argv[2]
const base=new URL(process.env.API_URL??'http://127.0.0.1:8080')
if(!dir||!process.env.API_KEY||!(base.protocol==='https:'||base.hostname==='127.0.0.1')) throw Error('Supply export directory, API_KEY and secure API_URL')
const files=['members_page_1','members_page_2','members_page_3','recent_claims']
for(const file of [...files,...files.toReversed(),'status']){
  const status=file==='status'
  const url=status?'/status':'/v1/ingest/'+(file==='recent_claims'?'claims':'members')
  const response=await fetch(new URL(url,base),{
    redirect:'error',headers:{authorization:'Bearer '+process.env.API_KEY,'content-type':'application/json'},
    method:status?'GET':'POST',body:status?undefined:await readFile(join(dir,file+'.json'))})
  if(!response.ok) throw Error('HTTP '+response.status+' for '+file)
  console.log(JSON.stringify({file,...await response.json()}))
}
