<script setup lang="ts">
import { ref, watch } from 'vue'
import { api, ApiError } from '../sales'
import type { Asset, Source, ConnectionDetail } from '../data'
const props=defineProps<{ item:Asset<Source>; detail:ConnectionDetail }>()
const emit=defineEmits<{done:[text:string];revoked:[]}>()
const password=ref(''), checked=ref(false), busy=ref(false), error=ref('')
const labels:Record<string,string>={REGISTER:'初次登记',UPDATE:'编辑凭据',ROTATE:'轮换凭据'}
function reset(){password.value='';checked.value=false;error.value=''}
watch(password,()=>{checked.value=false;error.value=''})
async function run(commit:boolean){
  if (busy.value||!password.value||commit&&!checked.value) return
  busy.value=true
  error.value=''
  try{
    await api('data/manage',{action:commit?'rotateCredential':'checkCredential',id:props.item.id,revision:props.item.revision,direct:{password:password.value}})
    if(commit){
      reset()
      emit('done','已轮换凭据。请重新构建快照，相关后台任务需重新复核。')
    } else checked.value=true
  }catch(e){
    checked.value=false
    if(e instanceof ApiError&&[401,403].includes(e.status)){reset();emit('revoked')}
    else error.value=e instanceof ApiError&&e.status===409?'连接已变更，请刷新后重新验证。':e instanceof ApiError&&e.status===503?'新凭据未通过连接或视图检查，未切换。':'请重新打开详情核对轮换记录。'
  }finally{busy.value=false}
}
</script>
<template>
  <details class="rotate" @toggle="!($event.target as HTMLDetailsElement).open && !busy && reset()">
    <summary>轮换凭据 · {{detail.direct?.username}} · {{detail.credentials[0]?new Date(detail.credentials[0].at).toLocaleDateString('zh-CN'):'暂无记录'}}</summary>
    <p>请先在数据库侧安排口令变更。这里只更新本连接保存的口令，地址、账号、授权视图不变。</p>
    <p>切换后保留巡检计划，旧快照失效，依赖此连接的服务任务需重新复核。</p>
    <label>新口令<input v-model="password" :disabled="busy" type="password" autocomplete="new-password" maxlength="512" /></label>
    <button :disabled="busy||!password" @click="run(false)">验证新口令</button>
    <button class="primary" :disabled="busy||!checked" @click="run(true)">确认轮换</button>
    <p v-if="checked" role="status">新连接及全部授权视图检查通过，尚未切换。</p>
    <p v-if="error" role="alert">{{error}}</p>
    <p v-for="entry in detail.credentials.slice(0,5)" :key="entry.revision">{{new Date(entry.at).toLocaleString('zh-CN')}} · {{labels[entry.body.operation]}} · 操作人 {{entry.actor}} · 修订 {{entry.body.sourceRevision}}</p>
  </details>
</template>
<style scoped>
.rotate{padding:12px 14px;background:#f1f7f5;color:#203e4c;border:1px solid var(--border);border-radius:8px;margin:12px 0;font-size:13px}
summary{cursor:pointer;font-weight:600}
p{line-height:1.6}
button{margin:8px 8px 0 0}
[role=alert]{color:#943507}
</style>
