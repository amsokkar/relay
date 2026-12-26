import fs from 'node:fs'
import {fileURLToPath} from 'node:url'
const folder=fileURLToPath(new URL('../.relay-private/',import.meta.url))
const file=folder+'events.jsonl'
const event=process.argv[2]
if(event==='check'){
 const rows=fs.existsSync(file)?fs.readFileSync(file,'utf8').trim().split('\n').filter(Boolean).map(JSON.parse):[]
 const i=rows.findLastIndex(x=>x.event==='UserPromptSubmit' && x.prompt?.includes('RELAY-CHECK'))
 const end=i>=0 && rows.slice(i+1).find(x=>x.event==='Stop'&&(!x.session||!rows[i].session||x.session===rows[i].session))
 console.log('Test prompt:',i>=0?'OK':'missing','| Stop:',end?'OK':'missing','| Reply text:',end?.reply?'present':'not provided')
 if(!end)process.exitCode=1
}else{
 if(!['UserPromptSubmit','Stop'].includes(event))throw Error('Unknown event')
 let raw=''
 if(!process.stdin.isTTY)for await(const part of process.stdin.setEncoding('utf8'))raw+=part
 let data={}
 try{data=JSON.parse(raw)||{}}catch{}
 const entry={time:new Date().toISOString(),event,session:data.session_id??data.sessionId,
 prompt:event==='UserPromptSubmit'?(data.prompt??data.user_prompt??data.userPrompt??process.env.USER_PROMPT??raw):undefined,
 reply:event==='Stop'?(data.last_assistant_message??data.lastAssistantMessage):undefined}
 fs.mkdirSync(folder,{recursive:true,mode:0o700})
 fs.appendFileSync(file,JSON.stringify(entry)+'\n',{mode:0o600})
}
