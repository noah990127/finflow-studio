<script setup lang="ts">
import {ref, watch} from 'vue'
import {businessRequest} from '../api/business'
const props=defineProps<{projectId:string;connections:{key:string;title:string;writeFields:string[]}[];task:{id:string;owner:string;hours?:number;status:string;blocker?:string}}>()
const key=ref(props.connections[0].key)
const busy=ref(false),message=ref('')
type Op={id:string;status:string;error?:string}
const op=ref<Op>()
const plan=ref<{recordId:string;expectedRevision:string;operationKey:string;changes:Record<string,unknown>}>()
const fields={owner:'负责人',status:'状态',hours:'剩余小时',blocker:'阻塞原因'}
const previous=ref<Record<string,unknown>>({})
watch([key,()=>props.task],()=>{plan.value=undefined;op.value=undefined;message.value=''})
async function act(mode:'read'|'update'|'verify'){
  const path='/connections/'+encodeURIComponent(key.value)
  const target=props.task
  const connection=key.value
  busy.value=true;message.value=''
  try{
    if(mode==='read'){
      const remote=await businessRequest<{revision:string;values:Record<string,unknown>}>(props.projectId,path+'/records/'+encodeURIComponent(target.id))
      if(target!==props.task||key.value!==connection)return
      previous.value=remote.values
      const allowed=props.connections.find(c=>c.key===key.value)!.writeFields
      const changes:Record<string,unknown>={}
      for(const field of Object.keys(fields) as (keyof typeof fields)[]){
        const value=target[field]
        if(allowed.includes(field)&&value!=null&&value!=='待确认'&&value!==remote.values[field])changes[field]=value
      }
      if(!Object.keys(changes).length){message.value='没有可同步的变化';return}
      plan.value={recordId:target.id,expectedRevision:remote.revision,operationKey:crypto.randomUUID(),changes}
    }else{
      const result=mode==='update'?await businessRequest<Op>(props.projectId,path+'/updates','POST',plan.value):
        await businessRequest<Op>(props.projectId,path+'/operations/'+op.value!.id+'/verify','POST')
      if(target!==props.task||key.value!==connection)return
      op.value=result
      plan.value=undefined
      message.value=['VERIFIED','SUCCEEDED'].includes(result.status)?'已同步':result.error||'结果待核对'
    }
  }catch(e){message.value=(e as Error).message}
  finally{busy.value=false}
}
</script>
<template>
  <div>
    <select aria-label="任务空间" v-model="key" :disabled="busy"><option v-for="c in connections" :key="c.key" :value="c.key">{{c.title}}</option></select>
    任务 {{task.id}}
    <button v-if="op?.status==='UNKNOWN'" :disabled="busy" @click="act('verify')">核对同步结果</button>
    <template v-else-if="plan">
      <p v-for="(v,k) in plan.changes" :key="k">{{fields[k as keyof typeof fields]}}　{{previous[k]??'未填'}} → {{v}}</p>
      <button :disabled="busy" @click="act('update')">确认更新任务</button>
      <button :disabled="busy" @click="plan=undefined">取消</button>
    </template>
    <button v-else :disabled="busy" @click="act('read')">查看同步差异</button>
    <p role="status">{{message}}</p>
  </div>
</template>
<style scoped>
button,select{font:inherit;padding:5px 10px;max-width:100%;margin:4px;border:1px solid #cedaed;background:white;border-radius:5px}
</style>
