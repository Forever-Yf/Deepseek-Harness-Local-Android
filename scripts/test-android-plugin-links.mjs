import {registerHooks} from "node:module"
import {mkdtempSync as temp,mkdirSync as mkdir,writeFileSync as write,readFileSync as read,symlinkSync as symlink,existsSync as exists,rmSync as rm} from "node:fs"
import {resolve,join} from "node:path"
import {pathToFileURL} from "node:url"
import assert from "node:assert/strict"
const loader=pathToFileURL(resolve(process.argv[2],'lib/node_modules/@deepseek-ai/dsh-plugin-manager/lib/index.js')).href
registerHooks({load(url,ctx,next){let f=next(url,ctx);return url===loader ? {...f,source:String(f.source)+'\nexport {runProfilePnpm};\n'}:f}})
const {runProfilePnpm}=await import(loader)
for(let fixture of ['intact','broken','failed']){
 const h=temp(resolve(process.env.TMPDIR || '/tmp','dsh-offline-'))
 try {
 const dir=join(h,'profiles/web')
 mkdir(dir+'/node_modules',{recursive:true}); mkdir(h+'/plugin-sources/example',{recursive:true})
 const name=dir+'/node_modules/example'
 write(h+'/plugin-sources/example/package.json',JSON.stringify({name:'example',version:'1.0.0'}))
 symlink('../../../plugin-sources/example',name)
 write(dir+'/package.json',JSON.stringify({name:'test-offline',private:true,version:'1.0.0',dependencies:{example:'link:'+h+'/plugin-sources/example'}}))
 write(dir+'/pnpm-lock.yaml','lockfileVersion: "9.0"\n')
 assert(exists(name+'/package.json'))
 const run=h+'/fixture.cjs'
 write(run,`const fs=require("fs");if(process.argv[2]==="view") {console.log(JSON.stringify({name:"updated",version:"2.0.0"}));process.exit(0)}
 const a=JSON.parse(fs.readFileSync("package.json","utf8"))
 a.dependencies.updated="2.0.0"
 fs.writeFileSync("package.json",JSON.stringify(a))
 fs.mkdirSync("node_modules/updated",{recursive:true})
 fs.writeFileSync("node_modules/updated/package.json",JSON.stringify({name:"updated",version:"2.0.0",dsh:{bundle:{patch:"bundle.yml"}}}))
 fs.writeFileSync("node_modules/updated/bundle.yml","[]")
 if(process.env.FIXTURE!=="intact"){fs.unlinkSync('node_modules/example');fs.symlinkSync('../../../missing-root/plugin-sources/example','node_modules/example');fs.appendFileSync('pnpm-lock.yaml','note: changed\\n')}; process.exitCode=process.env.FIXTURE==="failed"?1:0;`)
 let r=await runProfilePnpm({dir,home:h,cwd:dir,profile:"web",installAnchor:h},['add','updated@2.0.0','--offline'],{command:process.execPath,args:[run],execution:"service",activateNewBundles:false,expected:{name:"updated",version:"2.0.0"},env:{HOME:h,FIXTURE:fixture},outputBytes:8192,idleTimeoutMs:6000})
 assert.equal(r.exitCode,fixture==='failed'?1:0)
 assert(exists(name+'/package.json'))
 assert.equal(read(dir+'/pnpm-lock.yaml','utf8').includes('changed'),fixture==='broken')
 assert.equal('updated' in JSON.parse(read(dir+'/package.json','utf8')).dependencies,fixture!=='failed')
 console.log('PASS local plugin link and profile consistency',fixture)
 } finally {rm(h,{recursive:true,force:true})}
}
