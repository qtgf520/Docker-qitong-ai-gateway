package com.qitong.gateway

/** 后台 JS 第三部分：密钥 + 规则 + 用量 + 设置 + 用户 */
object AdminJs3 {
  fun js(): String = """
// ===== API密钥 =====
// ★ v1.230 Key 默认隐藏（防截屏泄露）：列表只显示 sk-**** 末尾4位，点击才展开完整 key
  if(!window._keyMasked) window._keyMasked = true;
  window.maskKey = function(k){ if(!k) return ''; if(k.length <= 12) return k; return k.slice(0,3)+'****'+k.slice(-4); };
  window.toggleKeyShow = function(k, el){
   if(el.getAttribute('data-open') === '1'){ el.textContent = window.maskKey(k); el.setAttribute('data-open','0'); }
   else { el.textContent = k; el.setAttribute('data-open','1'); }
  };
  loaders.keys = function(){
 var box = $('view-keys');
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 api('/api/keys').then(function(r){
  state.keys = r.data || [];
  var rows = state.keys.map(function(k){
   var mt = (k.allowedModels && k.allowedModels.length) ? k.allowedModels.map(function(m){ return '<span class="badge blue">'+esc(m)+'</span>'; }).join(' ') : '<span style="color:var(--muted)">全部</span>';
   var keyJs = esc(k.key).replace(/'/g, '&#39;');
   return '<tr><td style="font-family:monospace;font-size:12px"><span style="cursor:pointer;border-bottom:1px dashed var(--muted)" onclick="toggleKeyShow(this.getAttribute(\'data-k\'),this)" data-k="'+esc(k.key)+'">'+esc(maskKey(k.key))+'</span> <button class="btn-ghost btn-sm" style="padding:0 6px;font-size:11px" onclick="copyKey(\''+keyJs+'\')">复制</button></td><td>'+esc(k.label)+'</td><td><span class="badge '+(k.enabled?'green':'red')+'">'+(k.enabled?'启用':'停用')+'</span></td><td>'+mt+'</td><td><span class="badge '+(k.qtaiSjAccess?'purple':'gray')+'">'+(k.qtaiSjAccess?'允许':'禁止')+'</span></td><td><span class="badge blue">'+esc(k.ownerName||'')+'</span></td><td><button class="btn-ghost" onclick="editKey(\''+keyJs+'\')">编辑</button> <button class="btn-ghost" style="color:var(--red)" onclick="delKey(\''+keyJs+'\')">删除</button></td></tr>';
  }).join('');
  box.innerHTML = [
   '<div class="action-bar"><button class="btn" onclick="addKey()">添加密钥</button></div>',
   '<div class="card"><div class="table-wrap"><table><thead><tr><th>密钥</th><th>标签</th><th>状态</th><th>可用模型</th><th>qtai-sj</th><th>属主</th><th>操作</th></tr></thead><tbody>' +
   rows + '<tr><td colspan="7" style="text-align:center;color:var(--muted)">' + (state.keys.length ? '' : '暂无密钥') + '</td></tr>' +
   '</tbody></table></div></div>'
  ].join('');
 });
};
// 复制密钥
window.copyKey = function(k){
 var txt = k.replace(/&#39;/g, "'");
 copyText(txt, '已复制密钥');
};
window.addKey = function(){
 // ★ v1.105 动态拉取当前用户可见模型（用户隔离：管理员=全部，普通用户=公用+自己的+被授权的），不再用全局缓存
 api('/api/models').then(function(mr){
  var mlist = (mr && mr.data) || [];
  var modelOpts = mlist.map(function(m){ return '<option value="'+esc(m.modelId)+'">'+esc((m.providerLabel? m.providerLabel+' · ':'')+m.displayName)+'</option>'; }).join('');
  var html = [
   '<div class="form-row"><label>密钥（留空自动生成）</label><input id="kKey" class="input"></div>',
   '<div class="form-row"><label>标签</label><input id="kLabel" class="input"></div>',
   '<div class="form-row"><label>允许的模型（Ctrl多选，留空=全部，仅当前用户可见模型）</label><select id="kModels" class="input" multiple size="4">'+modelOpts+'</select></div>',
   '<div class="form-row"><label><input type="checkbox" id="kQtai" checked>允许访问 qtai-sj</label></div>'
  ].join('');
  openModal('添加密钥', html, function(){
   var key = $('kKey').value.trim() || 'sk-qt-' + Math.random().toString(36).slice(2,12);
   var models = Array.from($('kModels').selectedOptions).map(function(o){ return o.value; });
   api('/api/keys', { method:'POST', body: { key: key, label: $('kLabel').value.trim(), allowedModels: models, qtaiSjAccess: $('kQtai').checked } }).then(function(r){
    if(r.code === 0){ toast('密钥: '+key, true); closeModal(); loaders.keys(); } else toast(r.msg, false);
   });
  });
 });
};
window.delKey = function(k){
 if(!confirm('删除密钥 '+k+' ?')) return;
 api('/api/keys/' + encodeURIComponent(k), { method:'DELETE' }).then(function(r){
  if(r.code === 0){ toast('已删除', true); loaders.keys(); } else toast(r.msg, false);
 });
};
// ===== 密钥编辑 =====
window.editKey = function(k){
 var entry = state.keys.find(function(x){ return x.key === k; });
 if(!entry){ toast('密钥不存在', false); return; }
 var modelOpts = '';
 api('/api/models').then(function(mr){
  (mr.data || []).forEach(function(m){ modelOpts += '<option value="'+esc(m.modelId)+'"'+(entry.allowedModels.indexOf(m.modelId)>=0?' selected':'')+'>'+esc(m.modelId)+'</option>'; });
  var html = [
   '<div class="form-row"><label>密钥</label><input class="input" value="'+esc(k)+'" disabled></div>',
   '<div class="form-row"><label>标签</label><input id="ekLabel" class="input" value="'+esc(entry.label||'')+'"></div>',
   '<div class="form-row"><label>状态</label><select id="ekEnabled" class="input"><option value="true"'+(entry.enabled?' selected':'')+'>启用</option><option value="false"'+(entry.enabled?'':' selected')+'>停用</option></select></div>',
   '<div class="form-row"><label>允许的模型（Ctrl多选，留空=全部）</label><select id="ekModels" class="input" multiple size="5">'+modelOpts+'</select></div>',
   '<div class="form-row"><label>qtai-sj 访问</label><select id="ekQtai" class="input"><option value="true"'+(entry.qtaiSjAccess?' selected':'')+'>允许</option><option value="false"'+(entry.qtaiSjAccess?'':' selected')+'>禁止</option></select></div>'
  ].join('');
  openModal('编辑密钥', html, function(){
   var models = Array.from($('ekModels').selectedOptions).map(function(o){ return o.value; });
   var body = { key: k, label: $('ekLabel').value.trim(), enabled: $('ekEnabled').value === 'true', allowedModels: models, qtaiSjAccess: $('ekQtai').value === 'true' };
   api('/api/keys/update', { method:'POST', body: body }).then(function(r){
    if(r.code === 0){ toast(r.msg, true); closeModal(); loaders.keys(); } else toast(r.msg, false);
   });
  });
 });
};
// ===== 路由规则 =====
loaders.rules = function(){
 var box = $('view-rules');
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 api('/api/rules').then(function(r){
  state.rules = r.data || [];
  var rows = state.rules.map(function(rule){
   return '<tr><td>'+esc(rule.name)+' <span class="badge '+(rule.enabled?'green':'red')+'">'+(rule.enabled?'启用':'停用')+'</span></td><td style="font-size:12px">'+esc(rule.pathPattern||'*')+'</td><td style="font-size:12px">'+esc(rule.modelPattern||'*')+'</td><td style="font-size:12px">'+esc(rule.apiKeyPattern||'*')+'</td><td><span class="badge '+(rule.action==='block'?'red':'blue')+'">'+(rule.action==='block'?'拒绝':'转发')+'</span></td><td><button class="btn-ghost" style="color:var(--red)" onclick="delRule('+rule.id+')">删除</button></td></tr>';
  }).join('');
  box.innerHTML = [
   '<div class="action-bar"><button class="btn" onclick="addRule()">添加规则</button></div>',
   '<div class="card"><div class="table-wrap"><table><thead><tr><th>名称</th><th>路径</th><th>模型</th><th>密钥</th><th>动作</th><th>操作</th></tr></thead><tbody>' +
   rows + '<tr><td colspan="6" style="text-align:center;color:var(--muted)">' + (state.rules.length ? '' : '暂无路由规则') + '</td></tr>' +
   '</tbody></table></div></div>'
  ].join('');
 });
};
window.addRule = function(){
 var html = [
  '<div class="form-row"><label>规则名称</label><input id="rName" class="input" value="新规则"></div>',
  '<div class="form-row"><label>路径匹配（*通配）</label><input id="rPath" class="input" value="*"></div>',
  '<div class="form-row"><label>模型匹配（*通配）</label><input id="rModel" class="input" value="*"></div>',
  '<div class="form-row"><label>API密钥匹配（*通配）</label><input id="rKey" class="input" value="*"></div>',
  '<div class="form-row"><label>动作</label><select id="rAction" class="input"><option value="route">转发</option><option value="block">拒绝</option></select></div>',
  '<div class="form-row"><label>优先级</label><input id="rPrio" class="input" type="number" value="0"></div>'
 ].join('');
 openModal('添加路由规则', html, function(){
  api('/api/rules', { method:'POST', body: { name: $('rName').value.trim()||'新规则', pathPattern: $('rPath').value.trim(), modelPattern: $('rModel').value.trim(), apiKeyPattern: $('rKey').value.trim(), action: $('rAction').value, priority: parseInt($('rPrio').value)||0, enabled: true } }).then(function(r){
   if(r.code === 0){ toast('已添加', true); closeModal(); loaders.rules(); } else toast(r.msg, false);
  });
 });
};
window.delRule = function(id){
 if(!confirm('删除该规则？')) return;
 api('/api/rules/' + id, { method:'DELETE' }).then(function(r){
  if(r.code === 0){ toast('已删除', true); loaders.rules(); } else toast(r.msg, false);
 });
};
// ===== 用量 =====
function fmtTime(ts){
 if(!ts) return '—';
 var d = new Date(ts);
 return d.toLocaleString('zh-CN', { hour12:false });
}
loaders.usage = function(){
 var box = $('view-usage');
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 api('/api/stats').then(function(r){
  var s = r.data;
  var rows = (s.usage || []).map(function(u,i){
   return '<tr><td>'+(i+1)+'</td><td>'+esc(u.model_key)+'</td><td>'+(u.calls||0)+'</td><td>'+fmtNum(u.total_tokens||0)+'</td><td>'+fmtBytes(u.upload_bytes||0)+'</td><td>'+fmtBytes(u.download_bytes||0)+'</td><td>¥'+(u.cost||0).toFixed(4)+'</td><td><button class="btn btn-danger btn-sm" onclick="delModelUsage(\''+esc(u.model_key).replace(/'/g,'&#39;')+'\')">删除</button></td></tr>';
  }).join('');
  // 传输明细（每次调用一条）
  api('/api/usage/recent').then(function(rr){
   var recent = (rr.data || []);
   var rrows = recent.map(function(u){
    var up = u.uploadBytes || 0, down = u.downloadBytes || 0, tt = u.totalTokens || 0;
    return '<tr><td>'+esc(u.modelKey||u.modelName||'')+'</td><td>'+fmtNum(u.promptTokens||0)+'</td><td>'+fmtNum(u.completionTokens||0)+'</td><td>'+fmtNum(tt)+'</td><td>'+fmtBytes(up)+'</td><td>'+fmtBytes(down)+'</td><td>¥'+(u.cost||0).toFixed(4)+'</td><td>'+esc(u.apiKeyLabel||'本地')+'</td><td style="font-size:12px;color:var(--muted)">'+fmtTime(u.createdAt)+'</td><td><button class="btn btn-danger btn-sm" onclick="delUsageRow('+(u.id||0)+')">删除</button></td></tr>';
   }).join('');
// 按密钥分组（对齐原APP apiKeyUsageRows；★v1.107 可单独删除该密钥全部用量）
   var keyRows = (s.apiKeyUsage || []).map(function(u,i){
    return '<tr><td>'+(i+1)+'</td><td>'+esc(u.api_key_label)+'</td><td>'+(u.calls||0)+'</td><td>'+fmtNum(u.total_tokens||0)+'</td><td>'+fmtBytes(u.upload_bytes||0)+'</td><td>'+fmtBytes(u.download_bytes||0)+'</td><td>¥'+(u.cost||0).toFixed(4)+'</td><td><button class="btn btn-danger btn-sm" onclick="clearKeyUsage(\''+esc(u.api_key_label).replace(/'/g,'&#39;')+'\')">删除</button></td></tr>';
  }).join('');
  // 模型下拉（用于按模型清理，来自汇总）
  var modelOpts = (s.usage || []).map(function(u){ return '<option value="'+esc(u.model_key)+'">'+esc(u.model_key)+'（'+(u.calls||0)+'次）</option>'; }).join('');
   box.innerHTML = [
    '<div class="action-bar" style="margin-top:2px">',
     '<button class="btn btn-danger" onclick="clearUsageAll()">清理全部用量</button>',
     '<span style="display:inline-flex;gap:6px;align-items:center;margin-left:4px"><select id="usageModelSel" class="input" style="width:200px;margin:0;padding:7px 10px">'+(modelOpts||'<option value="">暂无模型数据</option>')+'</select><button class="btn btn-ghost" onclick="clearUsageByModel()">按模型清理</button></span>',
     '<span style="font-size:12px;color:var(--muted);margin-left:auto">仅清理当前登录用户自己的数据</span>',
    '</div>',
    '<div class="grid grid-3">',
     '<div class="stat"><div class="num">'+fmtBytes(s.totalUpload)+'</div><div class="lbl">总上行</div></div>',
     '<div class="stat"><div class="num">'+fmtBytes(s.totalDownload)+'</div><div class="lbl">总下行</div></div>',
     '<div class="stat"><div class="num">'+(s.usage||[]).length+'</div><div class="lbl">模型维度</div></div>',
    '</div>',
    '<div class="card" style="margin-top:14px"><h3>按模型用量汇总 <span style="font-size:12px;color:var(--muted)">可单独删除该模型全部用量</span></h3><div class="table-wrap"><table><thead><tr><th>#</th><th>模型Key</th><th>调用</th><th>Tokens</th><th>上行</th><th>下行</th><th>费用</th><th>操作</th></tr></thead><tbody>' +
    rows + '<tr><td colspan="8" style="text-align:center;color:var(--muted)">' + ((s.usage||[]).length ? '' : '暂无用量') + '</td></tr>' +
    '</tbody></table></div></div>',
    '<div class="card" style="margin-top:14px"><h3>按API密钥用量 <span style="font-size:12px;color:var(--muted)">每个Key的调用汇总，可单独删除该Key全部用量</span></h3><div class="table-wrap"><table><thead><tr><th>#</th><th>密钥Label</th><th>调用</th><th>Tokens</th><th>上行</th><th>下行</th><th>费用</th><th>操作</th></tr></thead><tbody>' +
    keyRows + '<tr><td colspan="8" style="text-align:center;color:var(--muted)">' + ((s.apiKeyUsage||[]).length ? '' : '暂无密钥用量，发起API调用后显示') + '</td></tr>' +
    '</tbody></table></div></div>',
    '<div class="card" style="margin-top:14px"><h3>传输明细（每次调用）<span style="font-size:12px;color:var(--muted)">对齐原APP TokenUsage，每条=一次API传输</span></h3><div class="table-wrap"><table><thead><tr><th>模型</th><th>Prompt</th><th>输出</th><th>总Token</th><th>上行</th><th>下行</th><th>费用</th><th>密钥</th><th>时间</th><th>操作</th></tr></thead><tbody>' +
    rrows + '<tr><td colspan="10" style="text-align:center;color:var(--muted)">' + (recent.length ? '' : '暂无传输记录，发起API调用后显示') + '</td></tr>' +
    '</tbody></table></div></div>'
   ].join('');
  });
 });
};
// ===== 用量清理 / 删除（用户独立管理，管理员=全部） =====
window.clearUsageAll = function(){
 if(!confirm('确定清理全部用量记录？\n普通用户只清自己的，管理员清全部。')) return;
 api('/api/usage/clear', { method:'POST' }).then(function(r){
  if(r.code === 0){ toast('已清理', true); loaders.usage(); } else toast(r.msg, false);
 });
};
window.delUsageRow = function(id){
 if(!id){ toast('记录ID无效', false); return; }
 if(!confirm('确定删除这条用量记录？')) return;
 api('/api/usage/delete', { method:'POST', body: { id: id } }).then(function(r){
  if(r.code === 0){ toast('已删除', true); loaders.usage(); } else toast(r.msg, false);
 });
};
window.clearUsageByModel = function(){
 var sel = $('usageModelSel'); if(!sel || !sel.value){ toast('请选择模型', false); return; }
 if(!confirm('确定清理该模型的全部用量记录？')) return;
 api('/api/usage/clear-model', { method:'POST', body: { modelKey: sel.value } }).then(function(r){
  if(r.code === 0){ toast('已清理 ' + (r.data && r.data.deleted != null ? r.data.deleted : '') + ' 条', true); loaders.usage(); } else toast(r.msg, false);
 });
};
// ★ v1.108 按模型删除全部用量（按模型汇总表行内按钮）
window.delModelUsage = function(modelKey){
 var mk = String(modelKey||'').replace(/&#39;/g, "'");
 if(!mk){ toast('模型Key无效', false); return; }
 if(!confirm('确定删除该模型「'+mk+'」的全部用量统计？')) return;
 api('/api/usage/clear-model', { method:'POST', body: { modelKey: mk } }).then(function(r){
  if(r.code === 0){ toast('已删除 ' + (r.data && r.data.deleted != null ? r.data.deleted : '') + ' 条', true); loaders.usage(); } else toast(r.msg, false);
 });
};
// ★ v1.107 按 API Key 删除全部用量（单独删某个Key的统计）
window.clearKeyUsage = function(label){
 var lbl = String(label||'').replace(/&#39;/g, "'");
 if(!lbl){ toast('密钥标识无效', false); return; }
 if(!confirm('确定删除该密钥「'+lbl+'」的全部用量统计？')) return;
 api('/api/usage/clear-key', { method:'POST', body: { label: lbl } }).then(function(r){
  if(r.code === 0){ toast('已删除 ' + (r.data && r.data.deleted != null ? r.data.deleted : '') + ' 条', true); loaders.usage(); } else toast(r.msg, false);
 });
};
// ===== 记忆独立页（大脑记忆 + 记忆配置） =====
loaders.memory = function(){
 var box = $('view-memory');
 if(!box) return;
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 // ★ v1.166 记忆隔离升级：先取当前用户角色（管理员默认只看自己的记忆；可切「全部来源」或「按用户查」）
 api('/api/auth/me').then(function(meRes){
  var me = (meRes && meRes.code === 0 && meRes.data) || {};
  var isAdmin = me.role === 'admin';
  var memView = localStorage.getItem('qt_memView') || 'mine';
  var memUid = localStorage.getItem('qt_memUid') || '';
  var memOpenid = localStorage.getItem('qt_memOpenid') || '';
  var memBotId = localStorage.getItem('qt_memBotId') || '';
  box.innerHTML = '<div class="action-bar">' +
   '<button class="btn" onclick="addMemory()">+ 添加记忆</button>' +
   '<button class="btn-ghost" onclick="loaders.memory()">刷新</button>' +
   (isAdmin ? '<select id="memViewSel" class="input" style="width:130px" onchange="memViewChange()"><option value="mine"'+(memView==='mine'?' selected':'')+'>我的记忆</option><option value="all"'+(memView==='all'?' selected':'')+'>全部来源</option><option value="user"'+(memView==='user'?' selected':'')+'>按用户查</option></select>' : '') +
   (isAdmin && memView==='user' ? '<span style="display:inline-flex;gap:6px;align-items:center">' +
    '<input id="memUidInput" class="input" style="width:110px" placeholder="账号ID" value="'+esc(memUid)+'">' +
    '<input id="memOpenidInput" class="input" style="width:150px" placeholder="QQ/微信 openid" value="'+esc(memOpenid)+'">' +
    '<input id="memBotIdInput" class="input" style="width:90px" placeholder="微信bot ID" value="'+esc(memBotId)+'">' +
    '<button class="btn-ghost btn-sm" onclick="memQueryUser()">查询</button></span>' : '') +
   '<span style="display:inline-flex;gap:6px;align-items:center">' +
    '<label style="display:flex;align-items:center;gap:4px;font-size:12px;color:var(--muted)"><input type="checkbox" id="memChkAll" onclick="memSelAll(this.checked)">全选</label>' +
    '<button class="btn-ghost btn-sm" onclick="memBatchDelete()">批量删除</button>' +
    '<button class="btn-ghost btn-sm" style="color:var(--red)" onclick="clearMemories()">清空</button>' +
    '<span id="memSelCount" style="font-size:11px;color:var(--muted)"></span>' +
   '</span>' +
   '<span style="font-size:12px;color:var(--muted);margin-left:auto">🧠 ' + (isAdmin ? '默认只看自己的记忆；「全部来源」看账号/QQ/微信/群所有，来源已备注' : '只显示你自己的记忆，按用户隔离') + '</span></div>' +
   '<div class="card" id="memListCard"><div style="color:var(--muted);padding:20px">加载中...</div></div>' +
   '<div class="card" id="memCfgCard2" style="margin-top:14px"><div style="color:var(--muted);padding:20px">加载配置中...</div></div>';
  // 记忆列表：按视图模式请求
  var q = '';
  if(isAdmin){
   if(memView==='all') q = '?all=1';
   else if(memView==='user'){
    if(memUid) q += '?uid=' + encodeURIComponent(memUid);
    else if(memOpenid){
     q = '?openid=' + encodeURIComponent(memOpenid);
     if(memBotId) q += '&botId=' + encodeURIComponent(memBotId);
    }
   }
   // mine：不传参（后端默认返回管理员自己的账号记忆）
  }
  api('/api/memory' + q).then(function(mr){
   var mc = $('memListCard'); if(!mc) return;
   var mems = (mr && mr.data) || [];
   // ★ v1.166 按来源筛选（全部来源视图下可用）
   var srcFilter = $('memSrcFilter') ? $('memSrcFilter').value : '';
   if(srcFilter){
    mems = mems.filter(function(m){
     var t = m.tags || '';
     if(srcFilter==='account') return t==='';
     if(srcFilter==='qq') return t.indexOf('qq:')===0;
     if(srcFilter==='wx') return t.indexOf('wx:')===0;
     if(srcFilter==='group') return t.indexOf('group:')===0;
     return true;
    });
   }
   if(!mems.length){ mc.innerHTML = '<h3>🧠 大脑记忆（'+mems.length+'条）</h3><div style="color:var(--muted);padding:12px">暂无记忆。AI 对话会自动保存关键信息到这里。</div>'; return; }
   var rows = mems.map(function(m){
    var srcNote = m.sourceNote || '';
    return '<tr data-memid="'+m.id+'">' +
     '<td><input type="checkbox" class="mem-chk" value="'+m.id+'" onclick="memSelChange()"></td>' +
     '<td><b>'+esc(m.title||'(无标题)')+'</b></td>' +
    '<td style="font-size:12px;max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">'+esc(m.content)+'</td>' +
    '<td><span class="badge '+(m.emotion==='happy'?'green':m.emotion==='sad'?'red':'purple')+'">'+esc(m.emotion)+'</span></td>' +
    '<td>'+m.importance+'</td>' +
    '<td>'+(srcNote ? '<span class="badge blue">'+esc(srcNote)+'</span>' : '<span style="color:var(--muted)">账号</span>')+'</td>' +
    '<td>'+new Date(m.timestamp).toLocaleString('zh-CN',{hour12:false})+'</td>' +
    '<td><button class="btn-ghost" style="color:var(--red)" onclick="delMemory('+m.id+')">删</button></td></tr>';
  }).join('');
  mc.innerHTML = '<h3>🧠 大脑记忆（'+mems.length+'条）</h3><div class="table-wrap"><table><thead><tr><th style="width:28px"><input type="checkbox" onclick="memSelAll(this.checked)"></th><th>标题</th><th>内容</th><th>情感</th><th>重要</th><th>来源</th><th>时间</th><th>操作</th></tr></thead><tbody>'+rows+'</tbody></table></div>';
 });
 // 记忆配置
 api('/api/memory/config').then(function(cr){
  var cc = $('memCfgCard2'); if(!cc) return;
  var c = (cr && cr.data) || {};
  cc.innerHTML = '<h3>⚙️ 记忆配置</h3>' +
   '<div class="form-row"><label><input type="checkbox" id="mc2Enabled"'+(c.enabled?' checked':'')+'> 启用记忆系统</label></div>' +
   '<div class="form-row"><label><input type="checkbox" id="mc2Independent"'+(c.modelIndependent?' checked':'')+'> 模型独立记忆</label><small style="color:var(--muted);display:block;margin-top:4px">开启后各模型记忆互相隔离</small></div>' +
   '<div class="form-row"><label>保存模式</label><select class="input" id="mc2Mode"><option value="frequent"'+(c.saveMode==='frequent'?' selected':'')+'>频繁保存</option><option value="normal"'+(c.saveMode==='normal'||!c.saveMode?' selected':'')+'>正常保存</option><option value="occasional"'+(c.saveMode==='occasional'?' selected':'')+'>偶尔保存</option></select></div>' +
   '<div class="form-row"><label>沟通风格</label><input class="input" id="mc2Style" value="'+esc(c.communicationStyle||'自然亲切、像朋友聊天')+'"></div>' +
   '<button class="btn" onclick="saveMemoryCfg2()">保存配置</button>';
  });
 });   // ★ v1.166 闭合 /api/auth/me 回调
};
window.saveMemoryCfg2 = function(){
 api('/api/memory/config', { method:'POST', body: {
  enabled: $('mc2Enabled').checked ? 'true' : 'false',
  saveMode: $('mc2Mode').value,
  modelIndependent: $('mc2Independent').checked ? 'true' : 'false',
  communicationStyle: $('mc2Style').value
 } }).then(function(r){ if(r.code===0){ toast(r.msg, true); } else toast(r.msg, false); });
};
// ★ v1.166 记忆多选批量操作
function memSelAll(checked){
 var chks = document.querySelectorAll('.mem-chk');
 for(var i=0;i<chks.length;i++){ chks[i].checked = checked; }
 memSelChange();
}
function memSelChange(){
 var n = document.querySelectorAll('.mem-chk:checked').length;
 var el = $('memSelCount'); if(el) el.textContent = n ? '已选 '+n+' 项' : '';
 var all = document.querySelectorAll('.mem-chk');
 var chk = $('memChkAll'); if(chk) chk.checked = all.length > 0 && n === all.length;
}
window.memBatchDelete = function(){
 var ids = [];
 document.querySelectorAll('.mem-chk:checked').forEach(function(c){ ids.push(parseInt(c.value)); });
 if(!ids.length){ toast('请先勾选要删除的记忆', false); return; }
 if(!confirm('确定删除选中的 '+ids.length+' 条记忆？')) return;
 api('/api/memory/batch-delete', { method:'POST', body: { ids: JSON.stringify(ids) } }).then(function(r){
  toast(r.msg, r.code === 0);
  if(r.code === 0) loaders.memory();
 });
};
loaders.profile = function(){
 var box = $('view-profile');
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 api('/api/me/profile').then(function(r){
  if(r.code !== 0){ toast(r.msg, false); return; }
  var p = r.data || {};
  var isAdmin = p.role === 'admin';
  // ★ v1.146 动态读取套餐定义：免费版也显示真实额度，不再显“不限额度”
  var planName = p.planName || p.plan || '免费版';
  var planIntro = p.planIntro || '';
  // 免费版 floor：若后端没有额度（quotaLimit=0且 plan=free）则显示套餐定义中的默认 10 万
  var effQuota = p.quotaLimit;
  var quotaText = (effQuota>0) ? (fmtNum(p.quotaUsed||0)+' / '+fmtNum(effQuota)+' tokens') : '不限额度';
  var expireText=((p.planExpireAt||0)>0)?new Date(p.planExpireAt).toLocaleString('zh-CN',{hour12:false}):'永久有效';
  box.innerHTML = [
   '<div class="card" style="text-align:center;padding:26px">',
    '<div class="avatar">' + esc((p.displayName || p.username || '?').substring(0,1).toUpperCase()) + '</div>',
    '<h2 style="color:var(--text);font-size:18px">' + esc(p.displayName || p.username) + '</h2>',
    '<div><span class="badge ' + (isAdmin ? 'purple' : 'blue') + '">' + (isAdmin ? '管理员' : '普通用户') + '</span> <span style="color:var(--muted);font-size:12px">@' + esc(p.username) + '</span></div>',
   '</div>',
   '<div class="card"><h3>我的信息</h3>',
    '<div class="form-row"><label>用户名</label><div class="input" style="background:var(--inset)">' + esc(p.username) + '</div></div>',
    '<div class="form-row"><label>昵称</label><input id="pfName" class="input" value="' + esc(p.displayName || '') + '"></div>',
    '<div class="form-row"><label>绑定邮箱（用于提醒通知）</label><input id="pfEmail" class="input" value="' + esc(p.email || '') + '" placeholder="example@qq.com"></div>',
    '<div class="form-row"><label><input type="checkbox" id="pfNotify"' + (p.notifyEnabled ? ' checked' : '') + '>开启邮件提醒</label><small style="color:var(--muted);display:block;margin-top:4px">余额变动 / 工单回复等发送邮件通知</small></div>',
'<button class="btn" onclick="saveProfile()">保存个人资料</button>',
    '</div>',
    '<div class="card"><h3>账号授权码 <span style="font-size:12px;color:var(--muted)">一个 6 位码：群内绑定登录 + 外部 Agent 对接 MCP 通用</span></h3>' +
     '<div class="form-row"><label>账号授权码（长期有效，绑上即自动获取账号信息）</label><button class="btn" style="width:auto;padding:8px 20px;margin-top:0" onclick="genBindCode()">获取账号授权码</button></div>' +
     '<div id="bindCodeBox" style="color:var(--muted);font-size:12px">点「获取账号授权码」→ 得到 6 位码 → 在 QQ/微信群里发「账号授权码 123456」即完成绑定；同一个码填进 MCP 客户端 Authorization 头，外部 Agent 就能以你的身份调用本站 MCP 工具</div></div>',
    '<div class="card" id="quotaCard"><h3>我的额度 <span class="badge cyan">' + planName + '</span></h3>' +
     '<div id="quotaBox" style="color:var(--muted);font-size:12px">加载中...</div>' +
     '<div style="margin-top:10px;border-top:1px dashed var(--line,rgba(255,255,255,.12));padding-top:10px">' +
      '<label style="display:flex;align-items:center;gap:8px;cursor:pointer;font-size:13px">' +
       '<input type="checkbox" id="pfDebit" onchange="toggleDebit()">' +
       '<span><b>额度用完扣余额</b></span>' +
      '</label>' +
      '<div style="font-size:11px;color:var(--muted);margin-top:4px">开启后：免费额度 → 套餐额度 → 额度包全部用尽时，自动从余额扣费；关闭时额度用完即停止（默认关闭）</div>' +
     '</div>' +
     '<div style="margin-top:10px;display:flex;gap:8px;flex-wrap:wrap"><button class="btn" style="width:auto;padding:8px 18px;margin-top:0" onclick="doSubscribe()">续费 / 升级套餐</button><button class="btn" style="width:auto;padding:8px 18px;margin-top:0" onclick="doRedeem()">卡密兑换</button><button class="btn-ghost" style="padding:8px 14px" onclick="switchView(\'subs\')">购买额度包</button></div></div>',
'<div class="grid grid-2">',
     '<div class="card"><h3>账户</h3>' +
      '<div class="form-row"><label>余额</label><div style="font-size:20px;font-weight:700;color:var(--green)">¥' + (p.balance || 0).toFixed(2) + '</div></div>' +
      '<div class="form-row"><label>累计充值</label><div style="font-size:16px;color:var(--cyan)">¥' + (p.totalRecharge || 0).toFixed(2) + '</div></div>' +
      '<div class="form-row"><label>累计佣金收益</label><div style="font-size:16px;color:var(--amber, #f59e0b)">¥' + (p.totalCommission || 0).toFixed(2) + '</div></div>' +
      '<div style="font-size:11px;color:var(--muted)">下级消费返佣 + 别人用你添加的模型分成（余额账单可查明细）</div>' +
      '</div>',
    '<div class="card"><h3>邀请</h3><div class="form-row"><label>我的邀请码</label><div class="addr-line" onclick="copyText(\'' + esc(p.inviteCode || '') + '\')"><b style="font-family:monospace">' + esc(p.inviteCode || '-') + '</b> <span class="copy-tag"></span></div></div><div class="form-row"><label>佣金比例</label><div style="color:var(--muted);font-size:13px">' + Math.round((p.commissionRate||0.1)*100) + '%（他人消费付费模型时按此比例返佣/分成）</div></div><div class="form-row"><label>注册时间</label><div style="color:var(--muted);font-size:13px">' + new Date(p.createdAt).toLocaleString('zh-CN', {hour12:false}) + '</div></div></div>',
   '</div>',
    '<div class="card"><h3>余额账单 <button class="btn-ghost" style="padding:1px 8px;font-size:11px" onclick="loadBalanceLogs()">刷新</button></h3><div id="balLogBox" style="color:var(--muted);font-size:12px">加载中...</div></div>',
    '<div class="card"><h3>模型扣费记录 <button class="btn-ghost" style="padding:1px 8px;font-size:11px" onclick="loadUsageLogs()">刷新</button> <button class="btn-ghost" style="padding:1px 8px;font-size:11px;color:var(--red)" onclick="clearUsageLogs()">清空全部</button></h3><div id="usageLogBox" style="color:var(--muted);font-size:12px">加载中...</div></div>',
    '<div class="card"><h3>限流设置 <span style="font-size:12px;color:var(--muted)">QPS + 每日配额，0=不限</span></h3><div id="rateBox">加载中...</div></div>',
    // ★ v1.116 从网关设置迁移到个人中心：个人人格、修改密码、qtai-sj 大脑绑定、界面语言
    '<div class="card"><h3>个人人格配置 <small style="color:var(--muted)">让 qtai-sj 回复带上你设定的人设（按用户独立）</small></h3>' +
     '<div class="form-row"><label>名字</label><input id="psName" class="input" placeholder="如：綦小桐"></div>' +
     '<div class="form-row"><label>年龄</label><input id="psAge" class="input" placeholder="如：18岁"></div>' +
     '<div class="form-row"><label>性格</label><input id="psPersonality" class="input" placeholder="如：开朗、幽默、乐于助人"></div>' +
     '<div class="form-row"><label>语气</label><input id="psTone" class="input" placeholder="如：亲切、像朋友一样"></div>' +
     '<div class="form-row"><label>背景设定（多行）</label><textarea id="psBg" class="input" rows="4" placeholder="如：你是綦桐AI网关的智能助手，擅长帮助用户使用AI网关、解答问题、管理记忆..."></textarea></div>' +
     '<div class="form-row"><label>大五人格维度</label>' +
     '<div style="font-size:12px;color:var(--muted)">开放度 <input id="psO" type="range" min="0" max="1" step="0.05" value="0.5" style="width:120px"> <span id="psOv">0.5</span></div>' +
     '<div style="font-size:12px;color:var(--muted)">尽责性 <input id="psC" type="range" min="0" max="1" step="0.05" value="0.5" style="width:120px"> <span id="psCv">0.5</span></div>' +
     '<div style="font-size:12px;color:var(--muted)">外向性 <input id="psE" type="range" min="0" max="1" step="0.05" value="0.5" style="width:120px"> <span id="psEv">0.5</span></div>' +
     '<div style="font-size:12px;color:var(--muted)">宜人性 <input id="psA" type="range" min="0" max="1" step="0.05" value="0.5" style="width:120px"> <span id="psAv">0.5</span></div>' +
     '<div style="font-size:12px;color:var(--muted)">神经质 <input id="psN" type="range" min="0" max="1" step="0.05" value="0.5" style="width:120px"> <span id="psNv">0.5</span></div></div>' +
     '<div class="form-row"><label><input type="checkbox" id="psMem" checked>启用记忆系统</label></div>' +
     '<button class="btn" onclick="savePersona()">保存人格</button></div>',
    '<div class="card"><h3>修改密码</h3>' +
     '<div class="form-row"><label>旧密码</label><input id="chgOld" class="input" type="password" placeholder="输入旧密码"></div>' +
     '<div class="form-row"><label>新密码</label><input id="chgNew" class="input" type="password" placeholder="至少6个字符"></div>' +
     '<button class="btn" onclick="changePassword()">修改密码</button></div>',
    '<div class="card"><h3>两步验证 2FA <span class="badge ' + (p.totpEnabled ? 'green' : 'gray') + '">' + (p.totpEnabled ? '已开启' : '未开启') + '</span></h3>' +
     '<div style="font-size:12px;color:var(--muted);margin-bottom:8px">开启后登录需输入身份验证器 6 位动态码，防密码泄露/暴力破解</div>' +
     (p.totpEnabled ?
      '<button class="btn" style="width:auto;padding:8px 20px;margin-top:0" onclick="disableTotp()">关闭两步验证</button>' :
      '<button class="btn" style="width:auto;padding:8px 20px;margin-top:0" onclick="setupTotp()">开启两步验证</button>') +
     '<div id="totpBox" style="margin-top:10px"></div></div>',
    '<div class="card" id="brainCardP"><h3>qtai-sj 大脑绑定</h3><div style="color:var(--muted);padding:10px;font-size:13px">加载中...</div></div>',
    '<div class="card" id="langCardP"><h3>界面语言</h3><div style="color:var(--muted);padding:10px;font-size:13px">加载中...</div></div>'
  ].join('');

  // 加载余额账单
  loadBalanceLogs();
  // ★ v1.296 加载额度总览 + 余额扣费开关
  loadMyQuota();
  // ★ v77 加载模型扣费记录
  loadUsageLogs();
  // 加载限流配置
  api('/api/me/rate').then(function(rr){
   if(rr.code === 0 && rr.data){
    var rq = $('rateBox'); if(!rq) return;
    rq.innerHTML = '<div style="display:flex;gap:12px;align-items:flex-end;flex-wrap:wrap">' +
     '<div><label>每秒 QPS</label><input id="rateQps" class="input" type="number" min="0" value="' + (rr.data.qps || 60) + '" style="width:100px"></div>' +
     '<div><label>每日配额（次）</label><input id="rateDaily" class="input" type="number" min="0" value="' + (rr.data.daily || 10000) + '" style="width:140px"></div>' +
     '<button class="btn" style="width:auto;padding:8px 20px;margin-top:0" onclick="saveRate()">保存限流</button>' +
     '</div>';
   }
  });
  // ★ v1.116 迁移到个人中心：qtai-sj 大脑绑定 / 界面语言
  api('/api/qtai/brain').then(function(br){
   if(br && br.code === 0){
    var bc = $('brainCardP');
    if(bc){
     var brain = (br.data && br.data.brain) || '';
     bc.innerHTML = '<h3>qtai-sj 大脑绑定</h3>' +
      '<div class="form-row"><label>绑定模型Key（如 2::deepseek-flash，留空=自动）</label><input id="qtBrain" class="input" value="'+esc(brain)+'" placeholder="如 2::deepseek-flash"></div>' +
      '<button class="btn" onclick="saveBrain()">保存绑定</button>' +
      '<div style="margin-top:8px;font-size:12px;color:var(--muted)">绑定后 qtai-sj 优先使用该模型作为大脑回复</div>';
    }
   }
  });
  api('/api/me/language').then(function(lr){
   if(lr && lr.code === 0){
    var lc = $('langCardP');
    if(lc){
     var cur = (lr.data && lr.data.language) || 'zh';
     var LANGS = [
      ['zh','简体中文'],['zh-tw','繁體中文'],['en','English'],['ja','日本語'],['ko','한국어'],
      ['es','Español'],['fr','Français'],['de','Deutsch'],['ru','Русский'],['pt','Português'],
      ['vi','Tiếng Việt'],['th','ภาษาไทย'],['ar','العربية'],['hi','हिन्दी'],['id','Bahasa Indonesia']
     ];
     var opts = LANGS.map(function(l){ return '<option value="'+l[0]+'"'+(cur===l[0]?' selected':'')+'>'+l[1]+'</option>'; }).join('');
     lc.innerHTML = '<h3>界面语言</h3>' +
      '<div class="form-row"><label>选择语言</label><select id="langSel" class="input" onchange="saveLang()">'+opts+'</select></div>' +
      '<small style="color:var(--muted)">按用户独立存储，下次登录保留</small>';
    }
   }
  });
  // ★ v1.116 迁移到个人中心：人格回填
  api('/api/persona').then(function(pr){
   if(pr && pr.code === 0 && pr.data && pr.data.name !== undefined){
    var pp = pr.data;
    if($('psName')){ $('psName').value = pp.name || ''; }
    if($('psAge')){ $('psAge').value = pp.age || ''; }
    if($('psPersonality')){ $('psPersonality').value = pp.personality || ''; }
    if($('psTone')){ $('psTone').value = pp.tone || ''; }
    if($('psBg')){ $('psBg').value = pp.background || ''; }
    if($('psO')){ $('psO').value = pp.openness || 0.5; $('psOv').textContent = pp.openness || 0.5; }
    if($('psC')){ $('psC').value = pp.conscientiousness || 0.5; $('psCv').textContent = pp.conscientiousness || 0.5; }
    if($('psE')){ $('psE').value = pp.extraversion || 0.5; $('psEv').textContent = pp.extraversion || 0.5; }
    if($('psA')){ $('psA').value = pp.agreeableness || 0.5; $('psAv').textContent = pp.agreeableness || 0.5; }
    if($('psN')){ $('psN').value = pp.neuroticism || 0.5; $('psNv').textContent = pp.neuroticism || 0.5; }
    if($('psMem')){ $('psMem').checked = pp.memoryEnabled !== false; }
   }
  });
  ['psO','psC','psE','psA','psN'].forEach(function(id){
   var el = $('view-profile').querySelector('#'+id);
   if(el) el.addEventListener('input', function(){ $(''+id+'v').textContent = this.value; });
  });
 });
 };
 window.genBindCode = function(){
 api('/api/me/bind-code',{method:'POST'}).then(function(r){
  var el=$('bindCodeBox'); if(!el) return;
  if(r.code===0){
   var code=r.data&&r.data.code;
   el.innerHTML = '<div style="padding:10px;background:var(--inset);border-radius:6px;text-align:center">' +
    '<div style="font-size:11px;color:var(--muted)">你的账号授权码（长期有效，可反复使用）</div>' +
    '<div style="font-size:28px;font-weight:800;letter-spacing:6px;color:var(--cyan);font-family:monospace;padding:8px 0">'+esc(code)+'</div>' +
    '<div style="font-size:12px;color:var(--muted)">群里发：<b>账号授权码 '+esc(code)+'</b> 即完成绑定<br>MCP 客户端填：<b>Authorization: Bearer '+esc(code)+'</b></div>' +
    '<button class="btn" style="width:auto;padding:6px 16px;margin-top:8px" onclick="copyText(\''+esc(code)+'\')">复制</button>' +
    '<button class="btn-ghost" style="margin-top:8px" onclick="genBindCode()">刷新</button></div>';
   toast(r.msg, true);
  } else toast(r.msg||'生成失败', false);
 });
};
window.doSubscribe = function(){
 var html = [
  '<div class="form-row"><label>选择套餐</label><select id="subPlan" class="input"><option value="quota">额度版 ¥29/月</option><option value="subscription">订阅版 ¥99/月</option><option value="agent">代理版 ¥199/月</option><option value="business">商业版 ¥499/月</option></select></div>',
  '<div class="form-row"><label>续费月数</label><input id="subMonths" class="input" type="number" value="1" min="1" max="36"></div>',
  '<small style="color:var(--muted)">费用从账户余额扣除，续费后套餐到期时间自动顺延</small>'
 ].join('');
 openModal('续费 / 升级套餐', html, function(){
  var plan = $('subPlan').value; var months = parseInt($('subMonths').value)||1;
  api('/api/users/subscribe', { method:'POST', body: { plan: plan, months: months } }).then(function(r){
   if(r.code===0){ toast(r.msg, true); loaders.profile(); } else toast(r.msg, false);
  });
 });
};
window.doRedeem = function(){
 var html = [
  '<div class="form-row"><label>卡密</label><input id="rdCode" class="input" placeholder="QT..."></div>',
  '<small style="color:var(--muted)">输入购买的卡密，兑换后金额直接充入余额</small>'
 ].join('');
 openModal('卡密兑换', html, function(){
  var code = $('rdCode').value.trim();
  if(!code){ toast('请输入卡密', false); return; }
  api('/api/me/redeem', { method:'POST', body: { code: code } }).then(function(r){
   if(r.code===0){ toast(r.msg, true); closeModal(); loaders.profile(); } else toast(r.msg, false);
  });
 });
};
window.loadBalanceLogs = function(){
  api('/api/me/balance-logs').then(function(r){
   var el = $('balLogBox'); if(!el) return;
   var list = (r && r.data) || [];
   if(!list.length){ el.innerHTML = '<div style="color:var(--muted);padding:8px">暂无账单记录。充值/模型扣费后会显示在这里。</div>'; return; }
    var rows = list.map(function(b){
     var sign = (b.type === 'recharge' || b.type === 'commission') ? '+' : '';
     var color = (b.type === 'recharge' || b.type === 'commission') ? 'var(--green)' : 'var(--red)';
     var t = {recharge:'充值', consume:'扣费', commission:'返佣', admin_deduct:'管理员扣款'}[b.type] || b.type;
     var amt = b.amount || 0;
     // ★ v1.115 扣费金额精度：小额扣费（<0.005）也用 4 位小数显示，避免「扣了多少看不到」变成 ¥0.00
     var amtStr = (Math.abs(amt) > 0 && Math.abs(amt) < 0.005) ? amt.toFixed(4) : amt.toFixed(2);
     return '<tr><td>' + t + '</td><td style="color:' + color + ';font-weight:600">' + sign + '¥' + amtStr + '</td><td style="color:var(--muted)">' + esc(b.remark||'') + '</td><td style="font-size:11px;color:var(--muted)">' + new Date(b.createdAt).toLocaleString('zh-CN',{hour12:false}) + '</td></tr>';
    }).join('');
   el.innerHTML = '<div class="table-wrap"><table style="min-width:520px"><thead><tr><th>类型</th><th>金额</th><th>说明</th><th>时间</th></tr></thead><tbody>' + rows + '</tbody></table></div>';
  });
 };
 // ★ v77 模型扣费记录（/api/usage/recent 明细 + 清理 + 单删 + 按模型清理）
window.loadUsageLogs = function(){
  var el = $('usageLogBox'); if(!el) return;
  el.innerHTML = '<div style="color:var(--muted);padding:8px">加载中...</div>';
  api('/api/usage/recent?limit=100').then(function(r){
   var list = (r && r.data) || [];
   if(!list.length){ el.innerHTML = '<div style="color:var(--muted);padding:8px">暂无模型扣费记录。调用模型后会显示在这里。</div>'; return; }
   var rows = list.map(function(u){
    var cost = (u.cost||0);
    return '<tr>' +
     '<td style="font-family:monospace">' + esc(u.modelName || u.modelKey || '-') + '</td>' +
     '<td>¥' + cost.toFixed(4) + '</td>' +
     '<td>' + (u.totalTokens||0) + '</td>' +
     '<td style="font-size:11px;color:var(--muted)">' + (u.createdAt ? new Date(u.createdAt).toLocaleString('zh-CN',{hour12:false}) : '-') + '</td>' +
     '<td style="text-align:right"><button class="btn-ghost" style="padding:1px 8px;font-size:11px" onclick="delUsageLog(' + (u.id||0) + ')">删</button></td>' +
     '</tr>';
   }).join('');
   el.innerHTML = '<div style="font-size:11px;color:var(--muted);margin-bottom:6px">共 ' + list.length + ' 条（仅显示最近 100 条）。可单独删除某条，也可按模型清理。</div>' +
    '<div class="table-wrap"><table style="min-width:620px"><thead><tr><th>模型</th><th>扣费</th><th>Token</th><th>时间</th><th></th></tr></thead><tbody>' + rows + '</tbody></table></div>';
  });
 };
window.clearUsageLogs = function(){
  if(!confirm('确认清空全部模型扣费记录？此操作不可恢复')) return;
  api('/api/usage/clear', { method:'POST' }).then(function(r){
   if(r.code === 0){ toast(r.msg, true); loadUsageLogs(); } else toast(r.msg, false);
  });
 };
window.delUsageLog = function(id){
  if(!confirm('确认删除这条扣费记录？')) return;
  api('/api/usage/delete', { method:'POST', body: { id: id } }).then(function(r){
   if(r.code === 0){ toast(r.msg, true); loadUsageLogs(); } else toast(r.msg, false);
  });
 };
window.clearUsageModel = function(modelKey){
  if(!confirm('确认清空该模型全部扣费记录？')) return;
  api('/api/usage/clear-model', { method:'POST', body: { modelKey: modelKey } }).then(function(r){
   if(r.code === 0){ toast(r.msg, true); loadUsageLogs(); } else toast(r.msg, false);
  });
 };
window.saveProfile = function(){
 var email = $('pfEmail').value.trim();
 if(email && email.indexOf('@') < 0){ toast('邮箱格式不正确', false); return; }
 api('/api/me/profile', { method:'POST', body: { email: email, displayName: $('pfName').value.trim(), notifyEnabled: $('pfNotify').checked ? 'true' : 'false' } }).then(function(r){
  if(r.code === 0){ toast(r.msg, true); loaders.profile(); } else toast(r.msg, false);
 });
};
window.saveRate = function(){
 var qps = parseInt($('rateQps').value) || 0;
 var daily = parseInt($('rateDaily').value) || 0;
 api('/api/me/rate', { method:'POST', body: { qps: qps, daily: daily } }).then(function(r){
  if(r.code === 0){ toast(r.msg, true); } else toast(r.msg, false);
 });
};
// ===== 设置（★v1.111 瘦身：仅管理员可见全局配置；普通用户访问跳个人中心） =====
loaders.settings = function(){
 var box = $('view-settings');
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 api('/api/auth/me').then(function(me){
  var isAdmin = me && me.code === 0 && me.data && me.data.role === 'admin';
  if(!isAdmin){ box.innerHTML = '<div style="text-align:center;padding:60px;color:var(--muted)">🔒 网关设置为管理员专属，个人配置请在「个人中心」查看<br><br><button class="btn" onclick="switchView(\'profile\')">去个人中心</button></div>'; return; }
  api('/api/config').then(function(r){
  var cfg = r.data || {};
  box.innerHTML = [
   (isAdmin ? '<div class="card"><h3>网关设置</h3>' +
   '<div class="form-row"><label><input type="checkbox" id="cfgRequireKey"'+(cfg.require_api_key==='true'?' checked':'')+'>启用API密钥校验</label><small style="color:var(--muted);display:block;margin-top:4px">开启后本地除外，第三方请求需携带有效密钥</small></div>' +
   '<div class="form-row"><label><input type="checkbox" id="cfgFailover"'+(cfg.auto_failover!=='false'?' checked':'')+'>启用自动故障转移</label><small style="color:var(--muted);display:block;margin-top:4px">模型失败时自动切换池内下一个可用模型</small></div>' +
    // ★ v1.318.5 限额总开关（默认关闭 = 不限制，对齐 APP 版「不断线」）
    '<div class="form-row"><label><input type="checkbox" id="cfgLimitsEnforced"'+(cfg.limits_enforced==='true'?' checked':'')+'>⚠️ 启用限额强制拦截（默认关闭 = 不限制）</label><small style="color:var(--muted);display:block;margin-top:4px">关闭（推荐）：任何人都不会被限流挡住，与 APP 版行为一致。<br>开启后：服务商的「每分钟请求数 / 最大并发」与用户的 QPS/每日/RPM/TPM 才会真正生效——填 0 的项仍然不限制。</small></div>' +
    '<div class="form-row"><label>全站测速最小间隔（分钟，1-240，默认 10）</label><input id="cfgSpeedMin" class="input" type="number" min="1" max="240" value="'+esc(cfg.speed_min_interval_min||'10')+'" style="width:120px"><small style="color:var(--muted);display:block;margin-top:4px">防止多路自动测速并发把上游配额打满，导致真实对话撞 429 掉线</small></div>' +
    // ★ v1.318.6 上下文限制总开关（默认关闭 = 不拦 token）
    '<div class="form-row"><label><input type="checkbox" id="cfgCtxLimit"'+(cfg.context_limit_enabled==='true'?' checked':'')+'>⚠️ 启用上下文限制（默认关闭 = 不拦 token）</label><small style="color:var(--muted);display:block;margin-top:4px">关闭（推荐）：请求原样转发，不做任何裁剪，与 APP 版一致。<br>开启后：按「模型的上下文窗口」和「服务商的上下文上限」计算预算，超出的消息<b>不删除</b>，而是进入延迟队列排队，后续请求可补发。</small></div>' +
   '<div class="form-row"><label>活跃模型Key（qtai-sj 解析目标）</label><input id="cfgActive" class="input" value="'+esc(cfg.active_model_key||'')+'" placeholder="如 1::gpt-4o"></div>' +
'<div class="form-row"><label>强制故障池（逗号分隔）</label><input id="cfgPool" class="input" value="'+esc(cfg.forced_pool_keys||'')+'" placeholder="如 1::gpt-4o,1::gpt-3.5-turbo"></div>' +
    '<div class="form-row"><label><input type="checkbox" id="cfgHeartbeat"'+(cfg.heartbeat_enabled!=='false'?' checked':'')+'>启用自主心跳（qtai-sj 自检）</label><small style="color:var(--muted);display:block;margin-top:4px">无用户输入时检查记忆和任务，在活跃时段每 N 分钟自动自检一次，发现问题推送 QQ/微信</small></div>' +
    '<div class="form-row"><label>心跳间隔（分钟，5-1440，建议60）</label><input id="cfgHbm" class="input" type="number" min="5" max="1440" value="'+esc(cfg.heartbeat_interval_minutes||'60')+'" style="width:120px"></div>' +
    '<div class="form-row"><label>活跃时段开始（24h制）</label><input id="cfgHbStart" class="input" type="number" min="0" max="23" value="'+esc(cfg.heartbeat_active_start||'5')+'" style="width:80px"></div>' +
    '<div class="form-row"><label>活跃时段结束（24h制）</label><input id="cfgHbEnd" class="input" type="number" min="0" max="23" value="'+esc(cfg.heartbeat_active_end||'23')+'" style="width:80px"></div>' +
    '<div class="form-row"><label>心跳提示词（可选）</label><input id="cfgHbPrompt" class="input" value="'+esc(cfg.heartbeat_prompt||'')+'" placeholder="如：记得检查待办任务和重要记忆"></div>' +
    '<div class="form-row"><label><input type="checkbox" id="cfgMemory"'+(cfg.memory_enabled!=='false'?' checked':'')+'>启用记忆系统（AI 对话期间存储记忆，每条消息带上作为上下文）</label></div>' +
    '<div class="form-row"><label><input type="checkbox" id="cfgResponseCache"'+(cfg.response_cache!=='false'?' checked':'')+'>启用响应缓存（相同请求5分钟内直接返回，省token省延迟）</label><small style="color:var(--muted);display:block;margin-top:4px">实测：同请求首次 10.8s → 命中 0.02s，快 480 倍；普通闲聊/查询重复率高时收益最大</small></div>' +
    '<div class="form-row"><button class="btn-ghost btn-sm" onclick="loadCacheStats()">⚡ 缓存统计</button><span id="cacheStatsBox" style="font-size:12px;color:var(--muted);margin-left:8px"></span></div>' +
    '<div class="form-row"><label><input type="checkbox" id="cfgScheduledTasks"'+(cfg.scheduled_tasks_enabled!=='false'?' checked':'')+'>启用计划任务（AI 安排未来执行任务/提醒）</label></div>' +
     // ★ v1.318.9 线路重试参数（对齐需求「多线路同时连 / 上游卡了自动等待重试」）
     '<details style="margin:10px 0"><summary style="cursor:pointer;font-weight:600;font-size:13.5px">④ 线路重试（多 key 轮转 / 上游超时重试）</summary>' +
      '<div style="font-size:12px;color:var(--muted);margin:8px 0">多把 key 同时挂在一个服务商下时，一把撞限流自动换下一把重试；上游思考慢超时也会先等一会儿再试同一模型，而不是直接判死。</div>' +
      '<div class="form-row"><label>key 间重试等待（毫秒，默认 300）</label><input id="cfgKeyRetryDelay" class="input" type="number" min="0" max="10000" value="'+esc(cfg.key_retry_delay_ms||'300')+'" style="width:120px"><small style="color:var(--muted)">某把 key 撞 429/网络失败后，等多久换下一把 key 重试</small></div>' +
      '<div class="form-row"><label>同模型超时重试次数（0-3，默认 1）</label><input id="cfgSameModelRetry" class="input" type="number" min="0" max="3" value="'+esc(cfg.same_model_retry||'1')+'" style="width:120px"><small style="color:var(--muted)">上游超时后，同一模型最多再试几次（0=不重试，直接换模型）</small></div>' +
      '<div class="form-row"><label>限流重试次数（0-4，默认 2）</label><input id="cfgRateLimitRetry" class="input" type="number" min="0" max="4" value="'+esc(cfg.rate_limit_retry||'2')+'" style="width:120px"><small style="color:var(--muted)">上游返回 429/402 限流时，先等待（指数退避）再试同一模型，而不是直接空白；0=不重试</small></div>' +
     '<div class="form-row"><label>同模型重试等待（毫秒，默认 1500）</label><input id="cfgUpstreamRetryDelay" class="input" type="number" min="200" max="30000" value="'+esc(cfg.upstream_retry_delay_ms||'1500')+'" style="width:120px"><small style="color:var(--muted)">超时重试前先等多久，给上游一点喘息时间</small></div>' +
     '</details>' +
    '<button class="btn" onclick="saveSettings()">保存设置</button></div>' : '') +
    '<div class="card" id="bakCard"><h3>数据备份/恢复</h3><div style="color:var(--muted);padding:10px;font-size:13px">加载中...</div></div>',
    (isAdmin ? '<div class="card"><h3>模态路由 <span style="font-size:12px;color:var(--muted)">指定某类请求固定转发到哪个模型（留空/自动=默认全通）</span></h3>' +
     '<div class="form-row"><label>📝 文本对话 →</label><select id="mrText" class="input"><option value="">自动（默认全通）</option></select></div>' +
     '<div class="form-row"><label>🖼 图片理解（vision）→</label><select id="mrVision" class="input"><option value="">自动（默认全通）</option></select></div>' +
     '<div class="form-row"><label>🎤 语音（audio）→</label><select id="mrAudio" class="input"><option value="">自动（默认全通）</option></select></div>' +
     '<div class="form-row"><label>🎬 视频（video）→</label><select id="mrVideo" class="input"><option value="">自动（默认全通）</option></select></div>' +
     '<div class="form-row"><label>⬆ 输入/嵌入（embedding）→</label><select id="mrInput" class="input"><option value="">自动（默认全通）</option></select></div>' +
     '<div class="form-row"><label>⬇ 输出/语音合成（speech）→</label><select id="mrOutput" class="input"><option value="">自动（默认全通）</option></select></div>' +
     '<small style="color:var(--muted);display:block;margin-top:6px">💡 设置了模态路由后，对应类型的请求会直接转发到所选模型（不走故障转移）；不设置则按原逻辑自动分配。下拉模型来自当前可见模型列表。</small>' +
     '<button class="btn" style="margin-top:8px" onclick="saveModalRoute()">保存模态路由</button></div>' : '') +
    (isAdmin ? '<div class="card" id="notifyCard"><h3>通知设置</h3><div style="color:var(--muted);padding:10px;font-size:13px">加载中...</div></div>' : '')
   ].join('');
  // 模态路由：填充模型下拉 + 回填已保存配置（仅管理员）
  if(isAdmin){
   api('/api/models').then(function(mr){
    var mlist = (mr && mr.data) || [];
    var opts = '<option value="">自动（默认全通）</option>' + mlist.map(function(m){
     return '<option value="'+esc(m.providerId+'::'+m.modelId)+'">'+esc((m.providerLabel? m.providerLabel+' · ':'')+(m.customAlias||m.displayName))+'</option>';
    }).join('');
    ['mrText','mrVision','mrAudio','mrVideo','mrInput','mrOutput'].forEach(function(id){
     var el = $('view-settings').querySelector('#'+id);
     if(el){ el.innerHTML = opts; }
    });
    var map = { mrText:'modality_route_text', mrVision:'modality_route_vision', mrAudio:'modality_route_audio', mrVideo:'modality_route_video', mrInput:'modality_route_input', mrOutput:'modality_route_output' };
    Object.keys(map).forEach(function(id){
     var v = cfg[map[id]] || '';
     var el = $('view-settings').querySelector('#'+id);
     if(el && v){ el.value = v; }
    });
   });
  }
  // 通知设置（仅管理员）
  if(isAdmin){
   api('/api/notify/config').then(function(nr){
    if(nr && nr.code === 0){
     var n = nr.data || {};
     var nc = $('notifyCard');
     if(nc){
      nc.innerHTML = '<h3>通知设置（钉钉 / 邮箱）</h3>' +
       '<div class="form-row"><label><input type="checkbox" id="ntDing"'+((n.enable_dingtalk==="true")?' checked':'')+'>启用钉钉通知</label><small style="color:var(--muted);display:block;margin-top:4px">新用户注册 / 新工单时推送到钉钉群</small></div>' +
       '<div class="form-row"><label>钉钉 Webhook 地址</label><input id="ntWebhook" class="input" value="'+esc(n.dingtalk_webhook||'')+'" placeholder="https://oapi.dingtalk.com/robot/send?access_token=..."></div>' +
       '<hr style="border-color:var(--border);margin:10px 0">' +
       '<div class="form-row"><label><input type="checkbox" id="ntEmail"'+((n.enable_email==="true")?' checked':'')+'>启用邮箱通知</label></div>' +
       '<div class="form-row"><label>SMTP 服务器</label><input id="ntSmtpHost" class="input" value="'+esc(n.email_smtp_host||'')+'" placeholder="smtp.qq.com"></div>' +
       '<div class="form-row"><label>SMTP 端口（SSL默认465）</label><input id="ntSmtpPort" class="input" value="'+esc(n.email_smtp_port||'465')+'"></div>' +
       '<div class="form-row"><label>邮箱账号</label><input id="ntEmailUser" class="input" value="'+esc(n.email_username||'')+'" placeholder="xxx@qq.com"></div>' +
       '<div class="form-row"><label>邮箱授权码/密码</label><input id="ntEmailPwd" class="input" type="password" value="'+esc(n.email_password||'')+'" placeholder="SMTP 授权码"></div>' +
       '<div class="form-row"><label>收件人（管理员）</label><input id="ntEmailTo" class="input" value="'+esc(n.email_to||'')+'" placeholder="admin@example.com"></div>' +
       '<div class="action-bar"><button class="btn" onclick="saveNotifyCfg()">保存通知设置</button>&nbsp;<button class="btn-ghost" onclick="testNotifyCfg()">发送测试通知</button></div>' +
       '<small style="color:var(--muted)">通知事件：新用户注册、新工单提交（对齐 dingtalk-notification.php）</small>';
     }
    }
   });
  }
  // 数据备份/恢复
  api('/api/auth/me').then(function(me){
   var isAdmin = me && me.code===0 && me.data && me.data.role === 'admin';
   var bc = $('bakCard');
   if(bc){
    bc.innerHTML = '<h3>数据备份/恢复</h3>' +
     '<div style="display:flex;gap:8px;flex-wrap:wrap">' +
     '<button class="btn" onclick="exportData()">导出备份</button>' +
     '<button class="btn-ghost" onclick="importData()">导入恢复</button>' +
     '</div>' +
     '<small style="color:var(--muted);display:block;margin-top:6px">导出：服务商/模型/人格/记忆/自定义技能；导入：JSON 文件互传（APP 与线上互传）</small>';
   }
  });
 });
 });
};
window.savePersona = function(){
 var body = {
  name: $('psName').value.trim(), age: $('psAge').value.trim(), personality: $('psPersonality').value.trim(),
  tone: $('psTone').value.trim(), background: $('psBg').value.trim(),
  openness: parseFloat($('psO').value)||0.5, conscientiousness: parseFloat($('psC').value)||0.5,
  extraversion: parseFloat($('psE').value)||0.5, agreeableness: parseFloat($('psA').value)||0.5,
  neuroticism: parseFloat($('psN').value)||0.5, memoryEnabled: $('psMem').checked
 };
 api('/api/persona', { method:'POST', body: body }).then(function(r){
  if(r.code === 0){ toast(r.msg, true); } else toast(r.msg, false);
 });
};
// ===== 大脑记忆操作 =====
window.addMemory = function(){
 openModal('添加记忆', '<div class="form-row"><label>标题</label><input id="mmTitle" class="input"></div><div class="form-row"><label>内容</label><textarea id="mmContent" class="input" rows="4"></textarea></div><div class="form-row"><label>情感</label><select id="mmEmotion" class="input"><option value="neutral">中性</option><option value="happy">开心</option><option value="sad">难过</option><option value="surprised">惊讶</option><option value="angry">生气</option></select></div><div class="form-row"><label>重要性(0-10)</label><input id="mmImp" class="input" type="number" min="0" max="10" value="5"></div>', function(){
  var title = $('mmTitle').value.trim();
  var content = $('mmContent').value.trim();
  if(!content){ toast('请输入内容', false); return; }
  api('/api/memory', { method:'POST', body: { title: title, content: content, emotion: $('mmEmotion').value, importance: parseInt($('mmImp').value)||5 } }).then(function(r){
   if(r.code === 0){ toast('记忆已保存', true); closeModal(); loaders.settings(); } else toast(r.msg, false);
  });
 });
};
window.delMemory = function(id){
 if(!confirm('删除这条记忆？')) return;
 api('/api/memory/' + id, { method:'DELETE' }).then(function(r){
  if(r.code === 0){ toast('已删除', true); loaders.settings(); } else toast(r.msg, false);
 });
};
// ★ v1.166 记忆视图切换（管理员：我的记忆 / 全部来源 / 按用户查）
window.memViewChange = function(){
 var v = $('memViewSel') ? $('memViewSel').value : 'mine';
 localStorage.setItem('qt_memView', v);
 if(v !== 'user'){ localStorage.removeItem('qt_memUid'); localStorage.removeItem('qt_memOpenid'); localStorage.removeItem('qt_memBotId'); }
 loaders.memory();
};
window.memQueryUser = function(){
 var uid = $('memUidInput') ? $('memUidInput').value.trim() : '';
 var openid = $('memOpenidInput') ? $('memOpenidInput').value.trim() : '';
 var botId = $('memBotIdInput') ? $('memBotIdInput').value.trim() : '';
 if(!uid && !openid){ toast('请输入账号ID 或 openid', false); return; }
 localStorage.setItem('qt_memView', 'user');
 localStorage.setItem('qt_memUid', uid);
 localStorage.setItem('qt_memOpenid', openid);
 localStorage.setItem('qt_memBotId', botId);
 loaders.memory();
};
window.clearMemories = function(){
 var v = localStorage.getItem('qt_memView') || 'mine';
 // ★ v1.166 记忆隔离：管理员「全部来源」视图=清空全部记忆；其他视图=只清自己的账号记忆
 if(v === 'all'){
  if(!confirm('确定清空【全部来源】记忆（含所有账号/QQ/微信/群）？此操作不可恢复！')) return;
  api('/api/memory/clear-all', { method:'POST' }).then(function(r){
   if(r.code === 0){ toast(r.msg, true); loaders.memory(); } else toast(r.msg, false);
  });
  } else {
   if(!confirm('清空自己的记忆？')) return;
   api('/api/memory/clear', { method:'POST' }).then(function(r){
    if(r.code === 0){ toast(r.msg, true); loaders.memory(); } else toast(r.msg, false);
   });
  }
 };
window.saveBrain = function(){
 var brain = $('qtBrain').value.trim();
 api('/api/qtai/brain', { method:'POST', body: { brain: brain } }).then(function(r){
  if(r.code === 0){ toast(r.msg, true); } else toast(r.msg, false);
 });
};
window.saveLang = function(){
 var lang = $('langSel').value;
 api('/api/me/language', { method:'POST', body: { language: lang } }).then(function(r){
  if(r.code === 0){
   saveLangLocal(lang); // 立即应用本地菜单翻译
   toast(r.msg, true);
   // 刷新当前页使其内容跟随新语言
   var cur = document.querySelector('.view.active');
   if(cur){
    var pg = cur.id.replace('view-','');
    if(loaders[pg]) loaders[pg]();
   }
  } else toast(r.msg, false);
 });
};
window.saveMemoryCfg = function(){
 var body = {
  enabled: $('mcEnabled').checked ? 'true' : 'false',
  saveMode: $('mcMode').value,
  empathyLevel: $('mcEmp').value,
  thinkingDepth: $('mcThink').value,
  catchphrases: $('mcCatch').value.trim(),
  forbiddenWords: $('mcForbid').value.trim(),
  expertise: $('mcExpert').value.trim(),
  communicationStyle: $('mcStyle').value.trim(),
  modelIndependent: $('mcIndependent').checked ? 'true' : 'false'
 };
 api('/api/memory/config', { method:'POST', body: body }).then(function(r){
  if(r.code === 0){ toast(r.msg, true); } else toast(r.msg, false);
 });
};
window.saveNotifyCfg = function(){
 var body = {
  dingtalk_webhook: $('ntWebhook').value.trim(),
  enable_dingtalk: $('ntDing').checked ? 'true' : 'false',
  email_smtp_host: $('ntSmtpHost').value.trim(),
  email_smtp_port: $('ntSmtpPort').value.trim(),
  email_username: $('ntEmailUser').value.trim(),
  email_password: $('ntEmailPwd').value.trim(),
  email_to: $('ntEmailTo').value.trim(),
  email_tls: 'true',
  enable_email: $('ntEmail').checked ? 'true' : 'false'
 };
 api('/api/notify/config', { method:'POST', body: body }).then(function(r){
  if(r.code === 0){ toast(r.msg, true); } else toast(r.msg, false);
 });
};
window.testNotifyCfg = function(){
 api('/api/notify/test', { method:'POST', body: { message: '【綦桐AI网关】测试通知，配置成功！' } }).then(function(r){
  if(r.code === 0){ toast(r.msg, true); } else toast(r.msg, false);
 });
};
// ===== 数据备份/恢复 =====
window.exportData = function(){
 api('/api/backup/export').then(function(r){
  if(r.code === 0){
   var data = JSON.stringify(r.data, null, 2);
   var blob = new Blob([data], { type: 'application/json' });
   var url = URL.createObjectURL(blob);
   var a = document.createElement('a');
   a.href = url;
   a.download = 'qitong-backup-' + new Date().toISOString().slice(0,10) + '.json';
   a.click();
   URL.revokeObjectURL(url);
   toast('备份已导出', true);
  } else toast(r.msg, false);
 });
};
window.importData = function(){
 var inp = document.createElement('input');
 inp.type = 'file';
 inp.accept = '.json';
 inp.onchange = function(){
  var f = inp.files[0];
  if(!f) return;
  var reader = new FileReader();
  reader.onload = function(){
   try {
    var data = JSON.parse(reader.result);
    api('/api/backup/import', { method:'POST', body: data }).then(function(r){
     if(r.code === 0){ toast(r.msg, true); loaders.settings(); } else toast(r.msg, false);
    });
   } catch(e){ toast('文件格式错误', false); }
  };
  reader.readAsText(f);
 };
 inp.click();
};
// ★ v1.166 两步验证：开启流程（扫码→输入动态码→绑定）
window.setupTotp = function(){
  var box = $('totpBox'); if(!box) return;
  box.innerHTML = '<div style="color:var(--muted);font-size:13px">正在生成密钥...</div>';
  api('/api/auth/totp/generate').then(function(r){
   if(r.code !== 0){ box.innerHTML = '<div style="color:var(--red)">'+esc(r.msg||'生成失败')+'</div>'; return; }
   var d = r.data || {};
   box.innerHTML =
    '<div style="font-size:13px;color:var(--text);margin-bottom:8px">1️⃣ 用身份验证器（Google Authenticator / 微软验证器 / 微信小程序「TOTP」）扫描或手动输入：</div>' +
    '<div class="form-row"><label>密钥（手动输入）</label><div class="addr-line" onclick="copyText(\'' + esc(d.secret || '') + '\')"><b style="font-family:monospace;word-break:break-all">' + esc(d.secret || '') + '</b> <span class="copy-tag"></span></div></div>' +
    '<div style="font-size:12px;color:var(--muted);margin:6px 0">💡 二维码：<a href="' + esc(d.otpauth || '') + '" target="_blank" style="color:var(--cyan)">点击打开 otpauth 链接（多数身份验证器可直接扫码/识别）</a></div>' +
    '<div class="form-row"><label>2️⃣ 输入验证器显示的 6 位动态码</label><input id="totpCode" class="input" placeholder="6位数字" maxlength="6" inputmode="numeric" onkeydown="if(event.key===\'Enter\')doBindTotp()"></div>' +
    '<button class="btn" onclick="doBindTotp()">确认绑定</button>';
  });
};
window.doBindTotp = function(){
  var code = $('totpCode') ? $('totpCode').value.trim() : '';
  if(!code || code.length !== 6){ toast('请输入6位动态码', false); return; }
  // 重新生成一次密钥？不——先 get 到 secret 再绑定需要记住，这里从当前显示提取
  var secretBox = $('totpBox') ? $('totpBox').querySelector('[style*="font-family:monospace"]') : null;
  if(!secretBox){ toast('请先点击「开启两步验证」生成密钥', false); return; }
  var secret = secretBox.textContent.trim();
  api('/api/auth/totp/bind', { method:'POST', body: { secret: secret, code: code } }).then(function(r){
   if(r.code === 0){ toast(r.msg, true); loaders.profile(); } else toast(r.msg, false);
  });
};
window.disableTotp = function(){
  var box = $('totpBox'); if(!box) return;
  box.innerHTML =
   '<div class="form-row"><label>输入当前验证器动态码以关闭</label><input id="totpCode" class="input" placeholder="6位数字" maxlength="6" inputmode="numeric" onkeydown="if(event.key===\'Enter\')doDisableTotp()"></div>' +
   '<button class="btn" onclick="doDisableTotp()">确认关闭</button>';
};
window.doDisableTotp = function(){
  var code = $('totpCode') ? $('totpCode').value.trim() : '';
  if(!code || code.length !== 6){ toast('请输入6位动态码', false); return; }
  api('/api/auth/totp/disable', { method:'POST', body: { code: code } }).then(function(r){
   if(r.code === 0){ toast(r.msg, true); loaders.profile(); } else toast(r.msg, false);
  });
};
window.changePassword = function(){
 var oldPwd = $('chgOld').value;
 var newPwd = $('chgNew').value;
 if(!oldPwd || !newPwd){ toast('请填写旧密码和新密码', false); return; }
 if(newPwd.length < 6){ toast('新密码至少6个字符', false); return; }
 api('/api/auth/change-password', { method:'POST', body: { oldPassword: oldPwd, newPassword: newPwd } }).then(function(r){
  if(r.code === 0){
   toast(r.msg, true);
   setTimeout(function(){ localStorage.removeItem('qt_token'); location.href='/login'; }, 800);
  } else toast(r.msg, false);
 });
};
window.saveModalRoute = function(){
 var body = {
  modality_route_text: ($('mrText')?$('mrText').value:''),
  modality_route_vision: ($('mrVision')?$('mrVision').value:''),
  modality_route_audio: ($('mrAudio')?$('mrAudio').value:''),
  modality_route_video: ($('mrVideo')?$('mrVideo').value:''),
  modality_route_input: ($('mrInput')?$('mrInput').value:''),
  modality_route_output: ($('mrOutput')?$('mrOutput').value:'')
 };
 api('/api/config', { method:'POST', body: body }).then(function(r){
  if(r.code === 0){ toast('模态路由已保存', true); loaders.settings(); } else toast(r.msg, false);
 });
};
window.saveSettings = function(){
 api('/api/config', { method:'POST', body: { require_api_key: $('cfgRequireKey').checked?'true':'false', auto_failover: $('cfgFailover').checked?'true':'false', limits_enforced: ($('cfgLimitsEnforced')&&$('cfgLimitsEnforced').checked)?'true':'false', speed_min_interval_min: ($('cfgSpeedMin')?($('cfgSpeedMin').value||'10'):'10'), context_limit_enabled: ($('cfgCtxLimit')&&$('cfgCtxLimit').checked)?'true':'false', active_model_key: $('cfgActive').value.trim(), forced_pool_keys: $('cfgPool').value.trim(), heartbeat_enabled: $('cfgHeartbeat').checked?'true':'false', heartbeat_interval_minutes: ($('cfgHbm').value||'60'), heartbeat_active_start: ($('cfgHbStart').value||'5'), heartbeat_active_end: ($('cfgHbEnd').value||'23'), heartbeat_prompt: ($('cfgHbPrompt')?$('cfgHbPrompt').value.trim():''), memory_enabled: $('cfgMemory').checked?'true':'false', response_cache: ($('cfgResponseCache')?$('cfgResponseCache').checked?'true':'false':'true'), scheduled_tasks_enabled: $('cfgScheduledTasks').checked?'true':'false', key_retry_delay_ms: ($('cfgKeyRetryDelay')?($('cfgKeyRetryDelay').value||'300'):'300'), same_model_retry: ($('cfgSameModelRetry')?($('cfgSameModelRetry').value||'1'):'1'), upstream_retry_delay_ms: ($('cfgUpstreamRetryDelay')?($('cfgUpstreamRetryDelay').value||'1500'):'1500'), rate_limit_retry: ($('cfgRateLimitRetry')?($('cfgRateLimitRetry').value||'2'):'2') } }).then(function(r){
  if(r.code === 0){ toast('设置已保存', true); } else toast(r.msg, false);
 });
};
// ★ v93 缓存统计：后台设置页直接看缓存命中/清理（管理员）
window.loadCacheStats = function(){
 api('/api/config/cache-stats').then(function(r){
  var box = $('cacheStatsBox'); if(!box) return;
  if(r.code !== 0 || !r.data){ box.textContent = '获取失败'; return; }
  box.textContent = '共 '+r.data.total+' 条缓存，累计命中 '+r.data.hits+' 次';
  if(r.data.total > 0 && confirm('是否清空全部缓存？')){
   api('/api/config/cache-clear', { method:'POST' }).then(function(cr){
    if(cr.code === 0){ box.textContent = '已清空'; toast('缓存已清空', true); } else toast(cr.msg, false);
   });
  }
 });
};
// ===== 用户（可编辑：额度/绑定模型/角色/权限/重置密码） =====
var PERM_OPTS = [
 { id:'provider.manage', label:'管理服务商（含系统）' },
 { id:'model.manage', label:'管理模型（含系统）' },
 { id:'system.config', label:'修改系统配置' },
 { id:'keys.manage', label:'管理API密钥（含系统）' },
 { id:'rules.manage', label:'管理路由规则（含系统）' },
 { id:'users.manage', label:'用户管理' },
 { id:'system.speedtest', label:'全局测速/强制池' },
 { id:'data.export', label:'数据导出' }
];
loaders.users = function(){
 var box = $('view-users');
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 api('/api/users').then(function(r){
  var users = r.data || [];
  var rows = users.map(function(u){
   var quotaText = u.quotaLimit > 0 ? (fmtNum(u.quotaUsed) + ' / ' + fmtNum(u.quotaLimit) + ' tok') : (u.quotaUsed > 0 ? fmtNum(u.quotaUsed) + ' tok' : '不限');
   var bindTxt = (u.bindModels && u.bindModels.length) ? u.bindModels.map(function(m){ return '<span class="badge blue">'+esc(m)+'</span>'; }).join(' ') : '<span style="color:var(--muted)">全部模型</span>';
   var permTxt = (u.permissions && u.permissions.length) ? u.permissions.map(function(p){ return '<span class="badge purple">'+esc(p)+'</span>'; }).join(' ') : '<span style="color:var(--muted)">仅私有</span>';
   if(u.role === 'admin') permTxt = '<span class="badge green">全部权限</span>';
   var planMap={free:'免费版',quota:'额度版',subscription:'订阅版',agent:'代理版',business:'商业版'};var planTxt='<span class="badge cyan">'+(planMap[u.plan]||u.plan||'免费版')+'</span>';
   var planMap={free:'免费版',quota:'额度版',subscription:'订阅版',agent:'代理版',business:'商业版'};var planTxt='<span class="badge cyan">'+(planMap[u.plan]||u.plan||'免费版')+'</span>';
var balTxt = '<span style="color:var(--green);font-weight:700">¥'+(u.balance||0).toFixed(2)+'</span>';
    var roleBadge = u.role==='admin' ? '<span class="badge purple">管理员</span>' : (u.role==='agent' ? '<span class="badge amber">代理</span>' : '<span class="badge blue">用户</span>');
    return '<tr><td>'+esc(u.username)+'</td><td>'+esc(u.displayName)+'</td><td>'+roleBadge+'</td><td>'+planTxt+'</td><td>'+balTxt+' <button class="btn-ghost" style="padding:1px 8px;font-size:11px" onclick="rechargeUser('+u.id+',\''+esc(u.username)+'\')">充值</button> <button class="btn-ghost" style="padding:1px 8px;font-size:11px;color:var(--red)" onclick="deductUser('+u.id+',\''+esc(u.username)+'\')">扣款</button> <button class="btn-ghost" style="padding:1px 8px;font-size:11px;color:var(--cyan)" onclick="setBalanceUser('+u.id+',\''+esc(u.username)+'\','+(u.balance||0)+','+(u.totalRecharge||0)+')">调整</button></td><td>'+quotaText+'</td><td>'+bindTxt+'</td><td style="font-size:11px">'+permTxt+'</td><td style="font-size:11px;color:var(--muted)">'+(u.email?esc(u.email):'—')+'</td><td><button class="btn-ghost" onclick="editUser('+u.id+')">编辑</button> <button class="btn-ghost" style="color:var(--red)" onclick="delUser('+u.id+')">删除</button></td></tr>';
   }).join('');
   // 代理登录时提示管理自己的下级
   api('/api/auth/me').then(function(me){
    var isAgent = me && me.data && me.data.role === 'agent';
    box.innerHTML = [
     '<div class="card"><h3 style="display:flex;align-items:center;justify-content:space-between"> ' + (isAgent ? '我的下级用户' : '用户管理') + (isAgent ? '' : '<button class="btn" style="margin-left:6px" onclick="openGenCards()">🎫 生成卡密</button><button class="btn" onclick="openUserCreate()">+ 添加用户</button>') + '</h3><div id="planStatsBox" style="margin-bottom:12px"></div><div class="table-wrap"><table><thead><tr><th>用户名</th><th>昵称</th><th>角色</th><th>套餐</th><th>余额</th><th>额度使用</th><th>绑定模型</th><th>系统权限</th><th>邮箱</th><th>操作</th></tr></thead><tbody>' +
     rows + '<tr><td colspan="10" style="text-align:center;color:var(--muted)">' + (users.length ? '' : (isAgent ? '暂无下级用户，邀请注册或让客户填你的邀请码' : '暂无用户')) + '</td></tr>' +
     '</tbody></table></div><div style="margin-top:10px;color:var(--muted);font-size:12px">' + (isAgent ? '代理只能管理自己邀请/开通的下级客户；余额用于按模型价格扣费' : '注册页开放注册；可编辑用户角色 / 额度 / 绑定模型 / 系统权限；余额用于按模型价格扣费') + '</div></div>'
    ].join('');
    // ★ v1.141 套餐统计条（管理员）
    if(!isAgent){
     api('/api/admin/plan-stats').then(function(ps){
      var el=$('planStatsBox'); if(!el||!ps||ps.code!==0) return;
      var d=ps.data||{}; var rows=(d.distribution||[]).map(function(x){ return '<span class="badge cyan" style="margin-right:6px">'+x.name+' '+x.count+'人</span>'; }).join('');
      el.innerHTML='<div style="display:flex;flex-wrap:wrap;gap:8px;padding:10px 12px;background:var(--inset);border-radius:8px;font-size:12px">'+rows+'<span class="badge green">有效付费 '+((d.activePaid)||0)+'</span><span class="badge red">已过期 '+((d.expired)||0)+'</span><span class="badge amber">7天内到期 '+((d.expiringSoon)||0)+'</span><span style="color:var(--muted)">累计充值 ¥'+((d.totalRecharge)||0).toFixed(2)+'</span></div>';
     });
    }
   });
  });
 };
// ===== 管理员直接添加用户 =====
window.openGenCards = function(){
 var html = [
  '<div class="form-row"><label>面额（元）</label><input id="gcAmount" class="input" type="number" value="30" min="1"></div>',
  '<div class="form-row"><label>数量（1-500）</label><input id="gcCount" class="input" type="number" value="10" min="1" max="500"></div>',
  '<div class="form-row"><label>批次备注（可选）</label><input id="gcBatch" class="input" placeholder="如：双十一活动"></div>',
  '<small style="color:var(--muted)">生成后可在列表查看，复制卡密发给用户兑换充值</small>'
 ].join('');
 openModal('生成充值卡密', html, function(){
  var amount = parseFloat($('gcAmount').value)||0; var count = parseInt($('gcCount').value)||1; var batch = $('gcBatch').value.trim();
  api('/api/admin/gen-cards', { method:'POST', body: { amount: amount, count: count, batch: batch } }).then(function(r){
   if(r.code===0){ toast(r.msg, true); closeModal(); openCardsList(); } else toast(r.msg, false);
  });
 });
};
window.openCardsList = function(){
 api('/api/admin/cards').then(function(r){
  var list = (r && r.data) || [];
  var rows = list.map(function(c){
   var used = c.usedBy > 0;
   return '<tr><td style="font-family:monospace;font-size:12px">'+esc(c.code)+'</td><td>¥'+(c.amount||0).toFixed(2)+'</td><td>'+esc(c.batch||'')+'</td><td>'+(used?'<span class="badge red">已用</span>':'<span class="badge green">未用</span>')+'</td></tr>';
  }).join('');
  var html = '<div style="max-height:60vh;overflow-y:auto"><table><thead><tr><th>卡密</th><th>面额</th><th>批次</th><th>状态</th></tr></thead><tbody>'+(rows||'<tr><td colspan="4" style="text-align:center;color:var(--muted)">暂无卡密</td></tr>')+'</tbody></table></div>';
  openModal('卡密列表（最近 200 张）', html, function(){});
 });
};
window.openUserCreate = function(){
 var html = [
  '<div class="form-row"><label>用户名 *</label><input id="cuName" class="input" placeholder="至少3个字符"></div>',
  '<div class="form-row"><label>初始密码 *</label><input id="cuPwd" class="input" type="text" placeholder="至少6个字符，登录后可改"></div>',
  '<div class="form-row"><label>昵称</label><input id="cuDisplay" class="input" placeholder="选填"></div>',
  '<div class="form-row"><label>角色</label><select id="cuRole" class="input"><option value="user">普通用户</option><option value="agent">代理</option><option value="admin">管理员</option></select></div>',
  '<div class="form-row"><label>初始余额（元）</label><input id="cuBalance" class="input" type="number" step="0.01" value="0"></div>',
  '<div class="form-row"><label>额度上限（token，0=不限）</label><input id="cuQuota" class="input" type="number" value="0"></div>'
 ].join('');
 openModal('添加用户', html, function(){
  var body = { username: $('cuName').value.trim(), password: $('cuPwd').value, displayName: $('cuDisplay').value.trim(),
   role: $('cuRole').value, balance: parseFloat($('cuBalance').value)||0, quotaLimit: parseInt($('cuQuota').value)||0 };
  if(body.username.length < 3){ toast('用户名至少3个字符', false); return; }
  if(body.password.length < 6){ toast('密码至少6个字符', false); return; }
  api('/api/users/create', { method:'POST', body: body }).then(function(r){
   if(r.code === 0){ toast(r.msg, true); closeModal(); loaders.users(); } else toast(r.msg, false);
  });
 });
};
// ===== 用户扣款 =====
window.deductUser = function(id, name){
 openModal('扣款 - ' + name, '<div class="form-row"><label>扣款金额（元）</label><input id="dcAmount" class="input" type="number" step="0.01" min="0.01" placeholder="如 5.00"></div>', function(){
  var amount = parseFloat($('dcAmount').value);
  if(!amount || amount <= 0){ toast('请输入有效金额', false); return; }
  api('/api/users/deduct', { method:'POST', body: { id: id, amount: amount } }).then(function(r){
   if(r.code === 0){ toast(r.msg, true); closeModal(); loaders.users(); } else toast(r.msg, false);
  });
 });
};
// ★ v1.107 管理员调整余额 + 累计充值
window.setBalanceUser = function(id, name, curBal, curTotal){
 openModal('调整余额/累计充值 - ' + name,
  '<div class="form-row"><label>当前余额</label><div style="color:var(--green);font-weight:700">¥'+(curBal||0).toFixed(2)+'</div></div>'+
  '<div class="form-row"><label>设置余额（元）</label><input id="sbBal" class="input" type="number" step="0.01" min="0" value="'+(curBal||0)+'"></div>'+
  '<div class="form-row"><label>累计充值（元，供统计展示）</label><input id="sbTotal" class="input" type="number" step="0.01" min="0" value="'+(curTotal||0)+'"></div>'+
  '<div style="font-size:12px;color:var(--muted)">设置余额=直接改到该值；累计充值=改到该值（不影响余额）</div>', function(){
  var bal = parseFloat($('sbBal').value);
  var total = parseFloat($('sbTotal').value);
  if(isNaN(bal) || bal < 0){ toast('余额无效', false); return; }
  if(isNaN(total) || total < 0){ toast('累计充值无效', false); return; }
  api('/api/users/set-balance', { method:'POST', body: { id: id, balance: bal } }).then(function(r){
   if(r.code !== 0){ toast(r.msg, false); return; }
   api('/api/users/set-total-recharge', { method:'POST', body: { id: id, totalRecharge: total } }).then(function(r2){
    if(r2.code === 0){ toast('余额与累计充值已更新', true); closeModal(); loaders.users(); } else toast(r2.msg, false);
   });
  });
 });
};
// ===== 用户充值 =====
window.rechargeUser = function(id, name){
 openModal('充值 - ' + name, '<div class="form-row"><label>充值金额（元）</label><input id="rcAmount" class="input" type="number" step="0.01" min="0.01" placeholder="如 10.00"></div>', function(){
  var amount = parseFloat($('rcAmount').value);
  if(!amount || amount <= 0){ toast('请输入有效金额', false); return; }
  api('/api/users/recharge', { method:'POST', body: { id: id, amount: amount } }).then(function(r){
   if(r.code === 0){ toast(r.msg, true); closeModal(); loaders.users(); } else toast(r.msg, false);
  });
 });
};
// ===== 用户编辑（含权限设置） =====
window.editUser = function(id){
 api('/api/users').then(function(r){
  var users = r.data || [];
  var u = users.find(function(x){ return x.id===id; });
  if(!u){ toast('用户不存在', false); return; }
   var modelOpts = '';
   api('/api/models').then(function(mr){
    var models = mr.data || [];
    // 仅列出系统级模型（ownerId=0）作为绑定选项
    var sysModels = models.filter(function(m){ return m.ownerId === 0; });
    if(!sysModels.length) sysModels = models;
    sysModels.forEach(function(m){ modelOpts += '<option value="'+esc(m.modelId)+'"'+(u.bindModels.indexOf(m.modelId)>=0?' selected':'')+'>'+esc(m.modelId)+'</option>'; });
    // ★ v1.296 读取该用户额度总览（免费额度/套餐/订阅/余额），供管理员调整
    api('/api/admin/user/quota?userId='+id).then(function(qr){
    var qv = (qr && qr.data) || {};
    var permCheck = PERM_OPTS.map(function(p){
     var checked = (u.role === 'admin') || (u.permissions||[]).indexOf(p.id) >= 0;
     return '<label style="display:flex;align-items:center;gap:6px;margin:3px 0;font-size:13px"><input type="checkbox" class="usPermCb" value="'+p.id+'"'+(checked?' checked':'')+(u.role==='admin'?' disabled':'')+'> '+p.label+'</label>';
    }).join('');
    var html = [
     '<div class="form-row"><label>用户名</label><input class="input" value="'+esc(u.username)+'" disabled></div>',
     '<div class="form-row"><label>昵称</label><input id="euName" class="input" value="'+esc(u.displayName||'')+'"></div>',
     '<div class="form-row"><label>角色</label><select id="euRole" class="input"><option value="user"'+(u.role==='user'?' selected':'')+'>用户</option><option value="agent"'+(u.role==='agent'?' selected':'')+'>代理</option><option value="admin"'+(u.role==='admin'?' selected':'')+'>管理员</option></select></div>',
     '<div class="form-row"><label>套餐</label><select id="euPlan" class="input"><option value="free"'+(u.plan==='free'?' selected':'')+'>免费版</option><option value="quota"'+(u.plan==='quota'?' selected':'')+'>额度版</option><option value="subscription"'+(u.plan==='subscription'?' selected':'')+'>订阅版</option><option value="agent"'+(u.plan==='agent'?' selected':'')+'>代理版</option><option value="business"'+(u.plan==='business'?' selected':'')+'>商业版</option></select></div>',
     '<div class="form-row"><label>套餐额度上限（token，0=不限）</label><input id="euQuota" class="input" type="number" value="'+(u.quotaLimit||0)+'"></div>',
     '<div class="form-row"><label>套餐已用额度（token）</label><input id="euUsed" class="input" type="number" value="'+(u.quotaUsed||0)+'"></div>',
     '<div class="form-row"><label>免费额度上限（token）</label><input id="euFreeQuota" class="input" type="number" value="'+(qv.freeQuotaLimit||0)+'"><small style="color:var(--muted)">免费额度优先扣，扣完才扣套餐/额度包；当前已用 '+(qv.freeQuotaUsed||0)+'</small></div>',
     '<div class="form-row"><label>额度包剩余 / 余额</label><div style="font-size:13px;color:var(--muted)">额度包 '+(qv.subQuotaLeft||0)+' token　余额 ¥'+((qv.balance||0).toFixed(2))+'　余额扣费开关：'+(qv.allowDebitBalance?'<span style="color:var(--green)">已开启</span>':'<span style="color:var(--muted)">已关闭</span>')+'</div></div>',
     '<div class="form-row"><label>佣金比例 %（返佣/分成比例，默认10）</label><input id="euComm" class="input" type="number" step="1" min="0" max="100" value="'+Math.round((u.commissionRate||0.1)*100)+'"><small style="color:var(--muted)">下级/别人消费付费模型时，按此比例给该用户返佣/分成</small></div>',
     '<div class="form-row"><label>绑定模型（Ctrl多选，留空=全部）</label><select id="euModels" class="input" multiple size="4">'+modelOpts+'</select></div>',
     '<div class="form-row"><label>系统权限（勾选=可管理该系统资源）</label><div style="border:1px solid var(--border);border-radius:8px;padding:8px 12px">'+permCheck+'</div></div>',
     '<div class="form-row"><label>重置密码（留空不改）</label><input id="euPwd" class="input" type="password" placeholder="至少6个字符"></div>'
    ].join('');
    openModal('编辑用户 - ' + u.username, html, function(){
     var models = Array.from($('euModels').selectedOptions).map(function(o){ return o.value; });
     var perms = Array.from(document.querySelectorAll('.usPermCb')).filter(function(c){ return c.checked && !c.disabled; }).map(function(c){ return c.value; });
     var body = { id: id, displayName: $('euName').value.trim(), role: $('euRole').value, quotaLimit: parseInt($('euQuota').value)||0, quotaUsed: parseInt($('euUsed').value)||0, bindModels: models, permissions: perms, plan: $('euPlan').value, commissionRate: (parseFloat($('euComm').value)||0)/100 };
     var pwd = $('euPwd').value;
     if(pwd){ if(pwd.length < 6){ toast('密码至少6个字符', false); return; } body.newPassword = pwd; }
     var freeQ = parseInt($('euFreeQuota').value); if(isNaN(freeQ)) freeQ = 0;
     api('/api/users/update', { method:'POST', body: body }).then(function(rr){
      if(rr.code !== 0){ toast(rr.msg, false); return; }
      // 免费额度单独接口（不变更已用）
      api('/api/admin/user/free-quota', { method:'POST', body: { userId: id, limit: freeQ } }).then(function(fr){
       if(fr && fr.code === 0){ toast('用户已保存（免费额度 '+freeQ+'）', true); }
       else { toast((fr&&fr.msg)||'用户已保存，但免费额度设置失败', false); }
       closeModal(); loaders.users();
      });
     });
    });
    });
   });
 });
};
window.delUser = function(id){
 if(!confirm('确定删除该用户？')) return;
 api('/api/users/delete', { method:'POST', body: { id: id } }).then(function(r){
  if(r.code === 0){ toast(r.msg, true); loaders.users(); } else toast(r.msg, false);
 });
};
// ===== 工单中心（用户提交，管理员反馈，聊天式） =====
var currentTicketId = 0;
loaders.tickets = function(){
 var box = $('view-tickets');
 box.innerHTML = '<div class="action-bar"><button class="btn" onclick="openNewTicket()">提交新工单</button><span style="color:var(--muted);font-size:13px">遇到问题提交工单，管理员会尽快回复</span></div><div class="card" id="ticketListCard"><div style="text-align:center;color:var(--muted);padding:30px">加载中...</div></div>';
 api('/api/tickets').then(function(r){
  if(r.code !== 0){ toast(r.msg, false); return; }
  var list = r.data || [];
  var rows = list.map(function(t){
   var badge = t.status === 'open' ? '<span class="badge green">进行中</span>' : (t.status === 'closed' ? '<span class="badge gray">已关闭</span>' : '<span class="badge blue">'+esc(t.status)+'</span>');
   return '<tr><td><b>'+esc(t.title)+'</b><div style="font-size:12px;color:var(--muted);margin-top:4px;max-width:300px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">'+esc(t.lastMsg||'')+'</div></td><td>'+badge+'</td><td style="font-size:12px;color:var(--muted)">'+new Date(t.createdAt).toLocaleString('zh-CN',{hour12:false})+'</td><td><button class="btn-ghost" onclick="openTicket('+t.id+')">查看/回复</button> <button class="btn-ghost" style="color:var(--red)" onclick="delTicket('+t.id+')">删除</button></td></tr>';
  }).join('');
  $('ticketListCard').innerHTML = '<h3>我的工单</h3><div class="table-wrap"><table><thead><tr><th>标题</th><th>状态</th><th>时间</th><th>操作</th></tr></thead><tbody>' +
   rows + '<tr><td colspan="4" style="text-align:center;color:var(--muted)">' + (list.length ? '' : '暂无工单，点击上方按钮提交') + '</td></tr></tbody></table></div>';
 });
};
window.openNewTicket = function(){
 openModal('提交工单', '<div class="form-row"><label>工单标题</label><input id="tkTitle" class="input" placeholder="简要描述问题，如：某个模型不可用"></div>', function(){
  var title = $('tkTitle').value.trim();
  if(!title){ toast('请填写标题', false); return; }
  api('/api/tickets', { method:'POST', body: { title: title } }).then(function(r){
   if(r.code === 0){ toast('工单已提交', true); closeModal(); loaders.tickets(); } else toast(r.msg, false);
  });
 });
};
window.openTicket = function(id){
 currentTicketId = id;
 api('/api/tickets/' + id + '/messages').then(function(r){
  if(r.code !== 0){ toast(r.msg, false); return; }
  var msgs = r.data || [];
  var rows = msgs.map(function(m){
   var side = (m.role === 'admin') ? 'assistant' : 'user';
   return '<div class="msg-row '+side+'"><div class="bubble"><small style="color:var(--muted);display:block">'+esc(m.role==='admin'?'管理员':'我')+' · '+new Date(m.createdAt).toLocaleString('zh-CN',{hour12:false})+'</small>'+esc(m.content)+'</div></div>';
  }).join('');
  openModal('工单对话', '<div class="chat-box" style="height:340px"><div class="chat-msgs" id="tkMsgs">' + (rows || '<div class="msg-row system"><div class="bubble">暂无消息</div></div>') + '</div><div class="chat-input"><input id="tkInput" class="input" placeholder="输入回复... (Enter发送)" onkeydown="if(event.key===\'Enter\')sendTicketMsg()"><button class="btn" onclick="sendTicketMsg()">发送</button></div></div>' + (r.role==='admin' ? '<div style="margin-top:8px"><button class="btn-ghost" onclick="closeTicket('+id+')">关闭工单</button></div>' : ''), function(){}, { hideFooter:true });
  var el = $('tkMsgs'); if(el) el.scrollTop = el.scrollHeight;
 });
};
window.sendTicketMsg = function(){
 var input = $('tkInput'); if(!input) return;
 var content = input.value.trim(); if(!content || !currentTicketId) return;
 api('/api/tickets/' + currentTicketId + '/messages', { method:'POST', body: { content: content } }).then(function(r){
  if(r.code === 0){ openTicket(currentTicketId); } else toast(r.msg, false);
 });
};
window.closeTicket = function(id){
 if(!confirm('关闭该工单？')) return;
 api('/api/tickets/' + id + '/status', { method:'POST', body: { status: 'closed' } }).then(function(r){
  if(r.code === 0){ toast('工单已关闭', true); closeModal(); loaders.tickets(); } else toast(r.msg, false);
 });
};
window.delTicket = function(id){
 if(!confirm('删除该工单？')) return;
 api('/api/tickets/' + id + '/delete', { method:'POST' }).then(function(r){
  if(r.code === 0){ toast('工单已删除', true); loaders.tickets(); } else toast(r.msg, false);
 });
};
// ===== 日志中心（登录日志 + 操作日志；管理员=全部，普通用户=自己的，独立可见） =====
function fmtLogTime(ts){
 if(!ts) return '—';
 var d = new Date(ts);
 return d.toLocaleString('zh-CN',{hour12:false});
}
loaders.logs = function(){
 var box = $('view-logs');
 box.innerHTML = '<div class="action-bar"><button class="btn-ghost" style="color:var(--red)" onclick="clearLoginLogs()">清空登录日志</button><button class="btn-ghost" style="color:var(--red)" onclick="clearLogs()">清空操作日志</button><span style="color:var(--muted);font-size:13px">登录日志：登录IP/成功失败/时间；操作日志：登录/公告/工单/余额变动等</span></div>' +
  '<div style="display:flex;gap:6px;margin-bottom:14px;border-bottom:1px solid var(--border)">' +
   '<button class="log-tab on" id="logTabLogin" onclick="switchLogTab(\'login\')">🔐 登录日志</button>' +
   '<button class="log-tab" id="logTabOp" onclick="switchLogTab(\'op\')">📜 操作日志</button>' +
  '</div>' +
  '<div class="card" id="logsCard"><div style="text-align:center;color:var(--muted);padding:30px">加载中...</div></div>';
 loadLoginLogs();
};
window.switchLogTab = function(t){
 var lt = $('logTabLogin'), ot = $('logTabOp');
 if(lt) lt.className = 'log-tab' + (t === 'login' ? ' on' : '');
 if(ot) ot.className = 'log-tab' + (t === 'op' ? ' on' : '');
 if(t === 'login') loadLoginLogs(); else loadOpLogs();
};
function loadLoginLogs(){
 api('/api/logs/login').then(function(r){
  if(r.code !== 0){ toast(r.msg, false); return; }
  var list = r.data || [];
  var rows = list.map(function(l){
   var st = l.success ? '<span class="badge green">成功</span>' : '<span class="badge red">失败</span>';
   return '<tr><td>'+esc(l.username||'-')+'</td><td>'+st+'</td><td style="font-size:12px;color:var(--muted)">'+esc(l.ip||'')+'</td><td>'+esc(l.detail||'')+'</td><td style="font-size:12px;color:var(--muted)">'+fmtLogTime(l.createdAt)+'</td></tr>';
  }).join('');
  var card = $('logsCard'); if(!card) return;
  card.innerHTML = '<h3>🔐 登录日志</h3><div class="table-wrap"><table><thead><tr><th>用户</th><th>状态</th><th>IP</th><th>详情</th><th>时间</th></tr></thead><tbody>' +
   rows + '<tr><td colspan="5" style="text-align:center;color:var(--muted)">' + (list.length ? '' : '暂无登录日志') + '</td></tr></tbody></table></div>';
 });
}
function loadOpLogs(){
 api('/api/logs').then(function(r){
  if(r.code !== 0){ toast(r.msg, false); return; }
  var list = r.data || [];
  var rows = list.map(function(l){
   return '<tr><td>'+esc(l.username||'-')+'</td><td><span class="badge blue">'+esc(l.action)+'</span></td><td style="max-width:300px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">'+esc(l.detail||'')+'</td><td style="font-size:12px;color:var(--muted)">'+esc(l.ip||'')+'</td><td style="font-size:12px;color:var(--muted)">'+fmtLogTime(l.createdAt)+'</td></tr>';
  }).join('');
  var card = $('logsCard'); if(!card) return;
  card.innerHTML = '<h3>📜 操作日志</h3><div class="table-wrap"><table><thead><tr><th>用户</th><th>操作</th><th>详情</th><th>IP</th><th>时间</th></tr></thead><tbody>' +
   rows + '<tr><td colspan="5" style="text-align:center;color:var(--muted)">' + (list.length ? '' : '暂无日志') + '</td></tr></tbody></table></div>';
 });
}
window.clearLogs = function(){
 if(!confirm('清空全部操作日志？')) return;
 api('/api/logs/clear', { method:'POST' }).then(function(r){
  if(r.code === 0){ toast('已清空', true); loadOpLogs(); } else toast(r.msg, false);
 });
};
window.clearLoginLogs = function(){
 if(!confirm('清空全部登录日志？')) return;
 api('/api/logs/login/clear', { method:'POST' }).then(function(r){
  if(r.code === 0){ toast('已清空', true); loadLoginLogs(); } else toast(r.msg, false);
 });
};
// ===== 公告管理（仅管理员） =====
loaders.announcements = function(){
 var box = $('view-announcements');
 box.innerHTML = '<div class="action-bar"><button class="btn" onclick="openNewAnnouncement()">发布公告</button><span style="color:var(--muted);font-size:13px">公告将显示在首页顶部</span></div><div class="card" id="annCard"><div style="text-align:center;color:var(--muted);padding:30px">加载中...</div></div>';
 api('/api/announcements').then(function(r){
  if(r.code !== 0){ toast(r.msg, false); return; }
  var list = r.data || [];
  var rows = list.map(function(a){
   return '<tr><td>'+(a.isPinned?'<span class="badge red">置顶</span>':'')+' <b>'+esc(a.title)+'</b></td><td style="max-width:300px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">'+esc(a.content)+'</td><td style="font-size:12px;color:var(--muted)">'+new Date(a.createdAt).toLocaleString('zh-CN',{hour12:false})+'</td><td><button class="btn-ghost" onclick="editAnnouncement('+a.id+')">编辑</button> <button class="btn-ghost" style="color:var(--red)" onclick="delAnnouncement('+a.id+')">删除</button></td></tr>';
  }).join('');
  $('annCard').innerHTML = '<h3>公告管理</h3><div class="table-wrap"><table><thead><tr><th>标题</th><th>内容</th><th>时间</th><th>操作</th></tr></thead><tbody>' +
   rows + '<tr><td colspan="4" style="text-align:center;color:var(--muted)">' + (list.length ? '' : '暂无公告') + '</td></tr></tbody></table></div>';
 });
};
window.openNewAnnouncement = function(){
 openModal('发布公告', '<div class="form-row"><label>公告标题</label><input id="anTitle" class="input" placeholder="如：服务升级通知"></div><div class="form-row"><label>公告内容</label><textarea id="anContent" class="input" rows="4" placeholder="公告详情"></textarea></div><div class="form-row"><label><input type="checkbox" id="anPinned">置顶显示</label></div>', function(){
  var title = $('anTitle').value.trim();
  var content = $('anContent').value.trim();
  if(!title || !content){ toast('请填写标题和内容', false); return; }
  api('/api/announcements', { method:'POST', body: { title: title, content: content, isPinned: $('anPinned').checked ? 'true' : 'false' } }).then(function(r){
   if(r.code === 0){ toast('公告已发布', true); closeModal(); loaders.announcements(); } else toast(r.msg, false);
  });
 });
};
window.editAnnouncement = function(id){
 var all = null;
 api('/api/announcements').then(function(r){
  var a = (r.data || []).find(function(x){ return x.id === id; });
  if(!a){ toast('公告不存在', false); return; }
  openModal('编辑公告', '<div class="form-row"><label>公告标题</label><input id="anTitle" class="input" value="'+esc(a.title)+'"></div><div class="form-row"><label>公告内容</label><textarea id="anContent" class="input" rows="4">'+esc(a.content)+'</textarea></div><div class="form-row"><label><input type="checkbox" id="anPinned"'+(a.isPinned?' checked':'')+'>置顶显示</label></div>', function(){
   var title = $('anTitle').value.trim();
   var content = $('anContent').value.trim();
   if(!title || !content){ toast('请填写标题和内容', false); return; }
   api('/api/announcements/update', { method:'POST', body: { id: id, title: title, content: content, isPinned: $('anPinned').checked ? 'true' : 'false' } }).then(function(rr){
    if(rr.code === 0){ toast('公告已更新', true); closeModal(); loaders.announcements(); } else toast(rr.msg, false);
   });
  });
 });
};
window.delAnnouncement = function(id){
 if(!confirm('删除该公告？')) return;
 api('/api/announcements/delete', { method:'POST', body: { id: id } }).then(function(r){
  if(r.code === 0){ toast('公告已删除', true); loaders.announcements(); } else toast(r.msg, false);
 });
};
// ===== 关于我们（对齐原APP AboutScreen） =====
loaders.about = function(){
 var box = $('view-about');
 var ver = (typeof APP_VER !== 'undefined') ? APP_VER : '';
 box.innerHTML = [
  '<div class="card" style="text-align:center;padding:30px">',
   '<div class="avatar" style="margin:0 auto 12px;width:64px;height:64px;font-size:26px">綦</div>',
   '<h2 style="font-size:20px;color:var(--text)">綦桐AI网关</h2>',
   '<p style="color:var(--cyan);margin:6px 0">Docker Server v' + ver + '</p>',
   '<p style="color:var(--muted);font-size:13px">AI 网关管理工具 · 多租户 · 商业化 · 公益站</p>',
   '<hr style="border-color:var(--border);margin:16px 0">',
   '<div style="text-align:left;font-size:13px;line-height:2;color:var(--text)">',
    '<div><b>应用信息</b></div>',
    '<div>名称：綦桐AI网关 Docker版</div>',
    '<div>版本：v' + ver + '</div>',
    '<div>协议：Apache 2.0 开源</div>',
    '<div style="margin-top:10px"><b>核心功能</b></div>',
    '<div>· 多租户权限管控 / API密钥私有化</div>',
    '<div>· 商业化：余额/充值/扣款/模型定价</div>',
    '<div>· 三指标测速（TTFT/TPS/总耗时）+ 故障转移</div>',
    '<div>· AI大脑记忆 / 人格配置 / 技能系统</div>',
    '<div>· 分销返佣 / 公告 / 工单 / 操作日志</div>',
    '<div style="margin-top:10px"><b>联系我们</b></div>',
    '<div>GitHub：github.com/qtgf520/Docker-qitong-ai-gateway</div>',
   '</div>',
  '</div>'
 ].join('');
};
// ===== 启动 =====
// 先加载用户语言并应用菜单翻译
api('/api/me/language').then(function(lr){
 if(lr && lr.code === 0 && lr.data && lr.data.language){
  curLang = lr.data.language;
  localStorage.setItem('qt_lang', curLang);
  applyLang();
 }
});

// ===== v1.146 套餐管理页（管理员） =====
loaders.plans = function(){
 var box = $('view-plans'); if(!box) return;
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 api('/api/plans').then(function(r){
  var list = (r && r.data) || [];
  // ★ v1.299 按用户数排序（多的在前），并显示用户数徽章（实时同步 users.plan）
  list = list.slice().sort(function(a,b){ return (b.userCount||0)-(a.userCount||0); });
  var rows = list.map(function(p){
   var uc = p.userCount||0;
   return '<tr><td>'+esc(p.name)+'</td><td>¥'+(p.price||0).toFixed(2)+'/'+(p.months||1)+'月</td><td>'+((p.quotaLimit||0)>0?fmtNum(p.quotaLimit)+' tok':'不限')+'</td><td>QPS '+(p.rateQps||0)+'</td><td>'+esc(p.intro||'')+'</td><td><span class="badge '+(uc>0?'cyan':'gray')+'">'+uc+' 人</span></td><td>'+(p.enabled?'<span class="badge green">上架</span>':'<span class="badge red">下架</span>')+(p.builtin?'<span class="badge blue">内置</span>':'')+'</td><td><button class="btn-ghost" style="padding:1px 8px;font-size:11px" onclick="editPlan(\''+esc(p.code)+'\')">编辑</button> '+(p.builtin?'':'<button class="btn-ghost" style="padding:1px 8px;font-size:11px;color:var(--red)" onclick="delPlan(\''+esc(p.code)+'\')">删除</button>')+'</td></tr>';
  }).join('');
  box.innerHTML = [
   '<div class="card"><h3 style="display:flex;align-items:center;justify-content:space-between">套餐管理 <span><button class="btn" style="margin-right:6px" onclick="loaders.plans()">刷新数据</button><button class="btn" onclick="editPlan()">+ 新增套餐</button></span></h3>'+
   '<div style="color:var(--muted);font-size:12px;margin-bottom:8px">「用户数」实时同步：等于当前 plan=该套餐 的用户总数（按人数降序排列）。</div>'+
   '<div class="table-wrap"><table><thead><tr><th>名称</th><th>价格</th><th>额度</th><th>限速</th><th>介绍</th><th>用户数</th><th>状态</th><th>操作</th></tr></thead><tbody>'+
   (rows||'<tr><td colspan="8" style="text-align:center;color:var(--muted)">暂无套餐</td></tr>')+'</tbody></table></div></div>'
  ].join('');
 });
};
window.editPlan = function(code){
 api('/api/plans').then(function(r){
  var list = (r && r.data) || [];
  var p = code ? (list.find(function(x){ return x.code===code; }) || {}) : {};
  var html = [
   '<div class="form-row"><label>标识（英文数字下划线）</label><input id="plCode" class="input" value="'+esc(p.code||'')+'"'+(p.builtin?' disabled':'')+'></div>',
   '<div class="form-row"><label>名称</label><input id="plName" class="input" value="'+esc(p.name||'')+'"></div>',
   '<div class="form-row"><label>价格（元/月）</label><input id="plPrice" class="input" type="number" step="0.01" value="'+(p.price||0)+'"></div>',
   '<div class="form-row"><label>月数</label><input id="plMonths" class="input" type="number" value="'+(p.months||1)+'"></div>',
   '<div class="form-row"><label>额度上限（token，0=不限）</label><input id="plQuota" class="input" type="number" value="'+(p.quotaLimit||0)+'"></div>',
   '<div class="form-row"><label>QPS限速（0=不限）</label><input id="plQps" class="input" type="number" value="'+(p.rateQps||'60')+'"></div>',
   '<div class="form-row"><label>日限次数（0=不限）</label><input id="plDaily" class="input" type="number" value="'+(p.rateDaily||'10000')+'"></div>',
   '<div class="form-row"><label>介绍</label><textarea id="plIntro" class="input" rows="3">'+esc(p.intro||'')+'</textarea></div>',
   '<div class="form-row"><label><input type="checkbox" id="plEnabled"'+(p.enabled!==false?' checked':'')+'>上架售卖</label></div>'
  ].join('');
  openModal(code?'编辑套餐':'新增套餐', html, function(){
   var c = $('plCode').value.trim();
   if(!c){ toast('请填写标识', false); return; }
   api('/api/admin/plan/save', { method:'POST', body: { code:c, name:$('plName').value.trim(), price:parseFloat($('plPrice').value)||0, months:parseInt($('plMonths').value)||1, quotaLimit:parseInt($('plQuota').value)||0, rateQps:parseInt($('plQps').value)||60, rateDaily:parseInt($('plDaily').value)||10000, intro:$('plIntro').value.trim(), enabled:$('plEnabled').checked } }).then(function(rr){
    if(rr.code===0){ toast(rr.msg, true); closeModal(); loaders.plans(); } else toast(rr.msg, false);
   });
  });
  });
 };
window.delPlan = function(code){
 if(!confirm('确定删除该套餐？')) return;
 api('/api/admin/plan/delete', { method:'POST', body: { code:code } }).then(function(r){
  if(r.code===0){ toast(r.msg, true); loaders.plans(); } else toast(r.msg, false);
 });
};
// ===== v1.296 我的额度总览 + 余额扣费开关 =====
function loadMyQuota(){
 var box = $('quotaBox'); if(!box) return;
 api('/api/me/quota').then(function(r){
  if(!r || r.code !== 0 || !r.data){ box.innerHTML = '<div style="padding:6px">额度信息加载失败</div>'; return; }
  var q = r.data;
  var rows = [];
  function bar(used, limit, color){
   if(limit<=0) return '';
   var pct = Math.min(100, Math.round(used/limit*100));
   return '<div style="background:rgba(255,255,255,.08);border-radius:4px;height:6px;margin-top:4px;overflow:hidden"><div style="height:6px;width:'+pct+'%;background:'+color+'"></div></div>';
  }
  rows.push('<div style="padding:8px 0;border-bottom:1px dashed rgba(255,255,255,.08)">'+
   '<div style="display:flex;justify-content:space-between;font-size:13px"><span><b>免费额度</b></span><span style="color:var(--cyan)">'+fmtNum(q.freeQuotaLeft||0)+' 剩余 / '+fmtNum(q.freeQuotaLimit||0)+'</span></div>'+
   bar(q.freeQuotaUsed||0, q.freeQuotaLimit||0, 'var(--cyan,#06B6D4)')+'</div>');
  if((q.planQuotaLimit||0) > 0){
   rows.push('<div style="padding:8px 0;border-bottom:1px dashed rgba(255,255,255,.08)">'+
    '<div style="display:flex;justify-content:space-between;font-size:13px"><span><b>套餐额度</b></span><span style="color:var(--green)">'+fmtNum(q.planQuotaLeft||0)+' 剩余 / '+fmtNum(q.planQuotaLimit||0)+'</span></div>'+
    bar(q.planQuotaUsed||0, q.planQuotaLimit||0, 'var(--green,#22c55e)')+'</div>');
  }
  rows.push('<div style="padding:8px 0;border-bottom:1px dashed rgba(255,255,255,.08)">'+
   '<div style="display:flex;justify-content:space-between;font-size:13px"><span><b>额度包（订阅）</b></span><span style="color:var(--amber,#f59e0b)">'+fmtNum(q.subQuotaLeft||0)+' 剩余</span></div>'+
   '<div style="font-size:11px;color:var(--muted);margin-top:2px">按模型绑定的额度包，调用对应模型时优先抵扣</div></div>');
  rows.push('<div style="padding:8px 0">'+
   '<div style="display:flex;justify-content:space-between;font-size:13px;align-items:center"><span><b>合计可用额度</b></span><span style="font-size:17px;font-weight:700;color:var(--cyan)">'+fmtNum(q.totalQuotaLeft||0)+' token</span></div>'+
   '<div style="font-size:11px;color:var(--muted);margin-top:4px">余额：¥'+(q.balance||0).toFixed(2)+'　（扣费顺序：免费额度 → 额度包 → 套餐额度 → 余额）</div></div>');
  if((q.totalQuotaLeft||0) <= 0){
   rows.push('<div style="margin-top:8px;padding:8px 10px;border-radius:6px;background:rgba(239,68,68,.12);color:#f87171;font-size:12px">⚠ 额度已用完'+(q.allowDebitBalance?'，且余额不足，请充值':'，如需继续使用请开启下方「额度用完扣余额」或充值/购买额度包')+'</div>');
  }
  box.innerHTML = rows.join('');
  if($('pfDebit')) $('pfDebit').checked = !!q.allowDebitBalance;
 });
}
window.toggleDebit = function(){
 var el = $('pfDebit'); if(!el) return;
 var allow = !!el.checked;
 api('/api/me/quota/debit-switch', { method:'POST', body: { allow: allow } }).then(function(r){
  if(r && r.code === 0){ toast(r.msg, true); loadMyQuota(); }
  else { toast((r&&r.msg)||'设置失败', false); el.checked = !allow; }
 });
};
// ===== v1.297 首页额度总览（重要内容上首页，与个人中心同口径）=====
window.renderDashQuota = function(){
 var host = document.getElementById('dashQuotaCard');
 if(!host){
  // 容器缺失时自动插到余额卡之后（兼容旧版页面结构）
  var bal = document.querySelector('#view-dashboard .bal-card');
  if(!bal) return;
  host = document.createElement('div');
  host.className = 'dash-quota-card';
  host.id = 'dashQuotaCard';
  bal.parentNode.insertBefore(host, bal.nextSibling);
 }
 api('/api/me/quota').then(function(r){
  if(!r || r.code !== 0 || !r.data){ host.innerHTML = '<div class="card"><h3>我的额度</h3><div style="color:var(--muted);font-size:12px">额度信息加载失败</div></div>'; return; }
  var q = r.data;
  var items = [];
  items.push('<div class="stat"><div class="num" style="color:var(--cyan)">'+fmtNum(q.freeQuotaLeft||0)+'</div><div class="lbl">免费额度(token)</div></div>');
  if((q.planQuotaLimit||0)>0) items.push('<div class="stat"><div class="num" style="color:var(--green)">'+fmtNum(q.planQuotaLeft||0)+'</div><div class="lbl">套餐额度(token)</div></div>');
  items.push('<div class="stat"><div class="num" style="color:var(--amber,#f59e0b)">'+fmtNum(q.subQuotaLeft||0)+'</div><div class="lbl">额度包(token)</div></div>');
  items.push('<div class="stat"><div class="num" style="color:var(--cyan);font-size:22px">'+fmtNum(q.totalQuotaLeft||0)+'</div><div class="lbl">合计可用额度</div></div>');
  host.innerHTML = '<div class="card"><h3>我的额度 <span style="font-size:11px;color:var(--muted)">扣费顺序：免费 → 额度包 → 套餐 → 余额</span></h3>' +
   '<div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center">' +
    items.join('') +
    '<div style="margin-left:auto;font-size:12px;color:var(--muted);text-align:right">余额 ¥'+(q.balance||0).toFixed(2) +
     (q.allowDebitBalance ? '<br><span style="color:var(--green)">扣余额已开启</span>' : '<br><span style="color:var(--muted)">扣余额关闭（额度用尽即停）</span>') +
    '</div></div></div>';
 });
};
 // ===== v1.292 模型额度（单模型订阅额度包） =====
loaders.subs = function(){
 var box = $('view-subs'); if(!box) return;
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 api('/api/auth/me').then(function(me){
  var isAdmin = !!(me && me.code===0 && me.data && me.data.role==='admin');
  renderSubsPage(box, isAdmin);
 }).catch(function(){ renderSubsPage(box, false); });
};
function renderSubsPage(box, isAdmin){
 api('/api/sub-packs').then(function(r){
  var packs = (r && r.data) || [];
  var cards = packs.map(function(p){
   var per = (p.quotaLimit>0 && p.price>0) ? ('¥'+(p.price/p.quotaLimit*1000000).toFixed(2)+' / 百万token') : '';
   return '<div class="card" style="margin-bottom:10px"><h3 style="display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:6px">'+
    '<span>'+esc(p.name||'未命名')+'</span><span class="badge '+(p.enabled?'green':'red')+'">'+(p.enabled?'上架':'下架')+'</span></h3>'+
    '<div style="color:var(--muted);font-size:12px;margin:4px 0 8px">模型：'+esc(p.modelId||'—')+'　服务商ID：'+(p.providerId||'任意')+'</div>'+
    '<div style="font-size:13px;line-height:1.9">额度：<b>'+(p.quotaLimit||0)+'</b> token　价格：<b>¥'+(p.price||0).toFixed(2)+'</b>　有效期：'+((p.days||0)>0?(p.days+' 天'):'永久')+'　'+(per?('<span style="color:var(--muted)">'+per+'</span>'):'')+'</div>'+
    (p.intro?('<div style="color:var(--muted);font-size:12px;margin-top:6px">'+esc(p.intro)+'</div>'):'')+
    '<div style="margin-top:10px;display:flex;gap:8px;flex-wrap:wrap">'+
     '<button class="btn" onclick="buySubPack('+(p.id)+')">立即购买</button>'+
     (isAdmin?('<button class="btn-ghost" onclick="editSubPack('+(p.id)+')">编辑</button><button class="btn-ghost" style="color:var(--red)" onclick="delSubPack('+(p.id)+')">删除</button>'):'')+
    '</div></div>';
  }).join('');
  var mine = '<div class="card"><h3>我的模型额度</h3><div id="mySubs" style="color:var(--muted);font-size:12px">加载中...</div></div>';
var adminBtn = isAdmin ? '<div class="card"><h3 style="display:flex;justify-content:space-between;align-items:center">订阅包管理 <button class="btn" onclick="editSubPack()">+ 新增额度包</button></h3><div style="color:var(--muted);font-size:12px">管理员可定义「某服务商某模型 + 额度 + 价格」的额度包，用户购买后调用该模型优先抵扣额度。<br>「排序」字段决定货架前后顺序，数字小的排前面。</div></div>' : '';
   var adminSubsList = isAdmin ? '<div class="card"><h3 style="display:flex;justify-content:space-between;align-items:center">全站用户额度包记录 <button class="btn-ghost" style="padding:2px 10px;font-size:12px" onclick="loadAllSubsAdmin()">刷新</button></h3><div id="allSubsBox" style="color:var(--muted);font-size:12px">加载中...</div></div>' : '';
   box.innerHTML = adminBtn + adminSubsList + mine +
    '<div class="card"><h3>额度包货架</h3>'+(cards||'<div style="color:var(--muted);padding:12px">暂无可购买的额度包</div>')+'</div>';
   loadMySubs();
   if(isAdmin) loadAllSubsAdmin();
 });
};
function loadMySubs(){
 var el = $('mySubs'); if(!el) return;
 api('/api/me/subscriptions').then(function(r){
  var list = (r && r.data) || [];
  if(!list.length){ el.innerHTML = '<div style="padding:8px">还没有购买任何模型额度包。</div>'; return; }
  var rows = list.map(function(s){
   var pct = s.quotaLimit>0 ? Math.min(100, Math.round(s.quotaUsed/s.quotaLimit*100)) : 0;
   var expired = s.expireAt>0 && s.expireAt < Date.now();
   return '<tr><td>'+esc(s.packName||'')+'</td><td>'+esc(s.modelId||'')+'</td><td>'+fmtNum(s.quotaLeft)+' / '+fmtNum(s.quotaLimit)+'</td><td>'+
    '<div style="background:var(--bg2,#333);border-radius:4px;height:6px;width:80px;overflow:hidden"><div style="height:6px;width:'+pct+'%;background:var(--cyan,#06B6D4)"></div></div></td><td>'+
    (s.expireAt>0 ? new Date(s.expireAt).toLocaleDateString() : '永久')+(expired?' <span class="badge red">已过期</span>':'')+'</td></tr>';
  }).join('');
  el.innerHTML = '<div class="table-wrap"><table><thead><tr><th>额度包</th><th>模型</th><th>剩余/总额</th><th>进度</th><th>到期</th></tr></thead><tbody>'+rows+'</tbody></table></div>';
 });
}
// ★ v1.296 管理员：全站用户额度包记录（可见用户/剩余/到期）★ v1.299 支持改/删订单
function loadAllSubsAdmin(){
 var el = $('allSubsBox'); if(!el) return;
 api('/api/admin/subscriptions').then(function(r){
  var list = (r && r.data) || [];
  if(!list.length){ el.innerHTML = '<div style="padding:8px">暂无用户购买记录。</div>'; return; }
  var rows = list.map(function(s){
   var left = Math.max(0, (s.quotaLimit||0) - (s.quotaUsed||0));
   var pct = s.quotaLimit>0 ? Math.min(100, Math.round((s.quotaUsed||0)/s.quotaLimit*100)) : 0;
   var expired = (s.expireAt||0)>0 && s.expireAt < Date.now();
   return '<tr><td>'+esc(s.username||'-')+'</td><td>'+esc(s.packName||'')+'</td><td style="font-size:12px">'+esc(s.modelId||'')+'</td>'+
    '<td>'+fmtNum(left)+' / '+fmtNum(s.quotaLimit||0)+'</td>'+
    '<td><div style="background:var(--bg2,#333);border-radius:4px;height:6px;width:70px;overflow:hidden"><div style="height:6px;width:'+pct+'%;background:var(--cyan,#06B6D4)"></div></div></td>'+
    '<td>¥'+(s.price||0).toFixed(2)+'</td>'+
    '<td>'+(s.expireAt>0 ? new Date(s.expireAt).toLocaleDateString() : '永久')+(expired?' <span class="badge red">已过期</span>':'')+'</td>'+
    '<td><button class="btn-ghost" style="padding:1px 6px;font-size:11px" onclick="editSubOrder('+s.id+')">改</button> <button class="btn-ghost" style="padding:1px 6px;font-size:11px;color:var(--red)" onclick="delSubOrder('+s.id+')">删</button></td></tr>';
  }).join('');
  el.innerHTML = '<div class="table-wrap"><table><thead><tr><th>用户</th><th>额度包</th><th>模型</th><th>剩余/总额</th><th>进度</th><th>价格</th><th>到期</th><th>操作</th></tr></thead><tbody>'+rows+'</tbody></table></div>';
 });
}
window.loadAllSubsAdmin = loadAllSubsAdmin;
// ★ v1.299 管理员编辑订阅订单
window.editSubOrder = function(id){
 api('/api/admin/subscriptions').then(function(r){
  var s = ((r&&r.data)||[]).find(function(x){return x.id===id;}) || {};
  if(!s.id){ toast('订单不存在', false); return; }
  var html = [
   '<div style="font-size:12px;color:var(--muted);margin-bottom:8px">用户：'+esc(s.username||'')+'　订单 #'+id+'</div>',
   '<div class="form-row"><label>额度上限（token，0=不限）</label><input id="soQuotaLimit" class="input" type="number" value="'+(s.quotaLimit||0)+'"></div>',
   '<div class="form-row"><label>已用额度（token）</label><input id="soQuotaUsed" class="input" type="number" value="'+(s.quotaUsed||0)+'"></div>',
   '<div class="form-row"><label>到期时间戳（毫秒，0=永久）</label><input id="soExpire" class="input" type="number" value="'+(s.expireAt||0)+'"></div>',
   '<div class="form-row"><label>额度包名称</label><input id="soPack" class="input" value="'+esc(s.packName||'')+'"></div>',
   '<div class="form-row"><label><input type="checkbox" id="soEnabled"'+((s.enabled!==undefined&&!s.enabled)?'':' checked')+'>启用该订单</label></div>'
  ].join('');
  openModal('编辑订阅订单 #'+id, html, function(){
   var body = { id: id, quotaLimit: parseInt($('soQuotaLimit').value)||0, quotaUsed: parseInt($('soQuotaUsed').value)||0, expireAt: parseInt($('soExpire').value)||0, packName: $('soPack').value.trim(), enabled: $('soEnabled').checked };
   api('/api/admin/subscription/update', { method:'POST', body: body }).then(function(rr){
    if(rr.code===0){ toast(rr.msg, true); closeModal(); loadAllSubsAdmin(); } else toast(rr.msg, false);
   });
  });
 });
};
window.delSubOrder = function(id){
 if(!confirm('确定删除订阅订单 #'+id+'？删除后该用户将失去该模型额度。')) return;
 api('/api/admin/subscription/delete', { method:'POST', body: { id: id } }).then(function(r){
  if(r.code===0){ toast(r.msg, true); loadAllSubsAdmin(); } else toast(r.msg, false);
 });
};
window.buySubPack = function(id){
 api('/api/sub-packs').then(function(r){
  var pack = ((r&&r.data)||[]).find(function(x){return x.id===id;}) || {};
  var price = (pack.price||0).toFixed(2);
  if(!confirm('确认购买「'+(pack.name||'')+'」？\n额度 '+(pack.quotaLimit||0)+' token，价格 ¥'+price+'\n将从你的余额中扣除。')) return;
  api('/api/sub-packs/buy', { method:'POST', body: { packId: id } }).then(function(rr){
   if(rr.code===0){ toast('购买成功，额度已到账', true); loadMySubs(); } else toast(rr.msg||'购买失败', false);
  });
 });
};
window.editSubPack = function(id){
 var doEdit = function(packs){
  var p = id ? (packs.find(function(x){return x.id===id;})||{}) : {};
  api('/api/models').then(function(mr){
   var models = (mr&&mr.data)||[];
   // ★ v1.299 模型可搜索：下拉 + 关键字过滤输入框
   var html = [
    '<div class="form-row"><label>额度包名称</label><input id="spName" class="input" value="'+esc(p.name||'')+'" placeholder="例：DeepSeek-V3 百万token包"></div>',
    '<div class="form-row"><label>搜索模型（输入关键字过滤下方列表）</label><input id="spModelSearch" class="input" placeholder="输入模型ID或服务商名筛选..." oninput="filterSpModels(this.value)"></div>',
    '<div class="form-row"><label>绑定模型</label><select id="spModel" class="input" size="8" style="height:auto">'+models.map(function(m){
      var key=(m.providerId||0)+'::'+m.modelId;
      var sel=(p.providerId===m.providerId && p.modelId===m.modelId)?' selected':'';
      return '<option value="'+esc(key)+'"'+sel+' data-k="'+esc(((m.displayName||'')+' '+(m.modelId||'')+' P'+(m.providerId||0)).toLowerCase())+'">'+esc(m.displayName||m.modelId)+'（P'+(m.providerId||0)+'）</option>';
     }).join('')+'</select><small style="color:var(--muted);display:block;margin-top:4px">当前已选：<b id="spModelCur">'+(p.modelId?esc(p.modelId):'未选')+'</b></small></div>',
    '<div class="form-row"><label>额度（token）</label><input id="spQuota" class="input" type="number" value="'+(p.quotaLimit||1000000)+'"></div>',
    '<div class="form-row"><label>价格（元）</label><input id="spPrice" class="input" type="number" step="0.01" value="'+(p.price||6)+'"></div>',
    '<div class="form-row"><label>有效期（天，0=永久）</label><input id="spDays" class="input" type="number" value="'+(p.days!==undefined?p.days:30)+'"></div>',
    '<div class="form-row"><label>排序（小在前）</label><input id="spSort" class="input" type="number" value="'+(p.sort||0)+'"></div>',
    '<div class="form-row"><label>介绍</label><textarea id="spIntro" class="input" rows="2">'+esc(p.intro||'')+'</textarea></div>',
    '<div class="form-row"><label><input type="checkbox" id="spEnabled"'+(p.enabled!==false?' checked':'')+'>上架售卖</label></div>'
   ].join('');
   openModal(id?'编辑额度包':'新增额度包', html, function(){
    var mv = $('spModel').value.split('::');
    var body = { id: id||0, name: $('spName').value.trim(), providerId: parseInt(mv[0])||0, modelId: mv[1]||'', quotaLimit: parseInt($('spQuota').value)||0, price: parseFloat($('spPrice').value)||0, days: parseInt($('spDays').value)||0, intro: $('spIntro').value.trim(), enabled: $('spEnabled').checked, sort: parseInt($('spSort').value)||0 };
    api('/api/admin/sub-pack/save', { method:'POST', body: body }).then(function(rr){
     if(rr.code===0){ toast(rr.msg, true); closeModal(); loaders.subs(); } else toast(rr.msg, false);
    });
   });
   // 选中变化时更新提示
   setTimeout(function(){ var s=$('spModel'); if(s){ s.onchange=function(){ var t=$('spModelCur'); if(t) t.textContent = this.value.split('::')[1]||'未选'; }; } }, 50);
  });
 };
 if(id){ api('/api/sub-packs').then(function(r){ doEdit((r&&r.data)||[]); }); } else { doEdit([]); }
};
// ★ v1.299 搜索过滤模型下拉
window.filterSpModels = function(kw){
 var sel = $('spModel'); if(!sel) return;
 kw = (kw||'').trim().toLowerCase();
 Array.prototype.forEach.call(sel.options, function(op){
  if(!kw){ op.style.display=''; return; }
  var k = (op.getAttribute('data-k')||op.textContent).toLowerCase();
  op.style.display = k.indexOf(kw) >= 0 ? '' : 'none';
 });
};
window.delSubPack = function(id){
 if(!confirm('确定删除该额度包？（已购买用户的额度不受影响）')) return;
 api('/api/admin/sub-pack/delete', { method:'POST', body: { id: id } }).then(function(r){
  if(r.code===0){ toast(r.msg, true); loaders.subs(); } else toast(r.msg, false);
 });
};
// ===== v1.146 卡密中心页（管理员）★ v1.299 支持模型额度卡 + 多选/删除 =====
loaders.cards = function(){
 var box = $('view-cards'); if(!box) return;
 box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
 api('/api/admin/cards').then(function(r){
  var list = (r && r.data) || [];
  var rows = list.map(function(c){
   var used = c.usedBy > 0;
   var kindBadge = (c.kind==='model_quota') ? '<span class="badge purple">模型额度</span>' : '<span class="badge blue">余额</span>';
   var val = (c.kind==='model_quota')
     ? esc(c.modelId||'')+' · '+fmtNum(c.quotaTokens||0)+' tok'+((c.validDays||0)>0?(' · '+(c.validDays)+'天'):'')
     : '¥'+(c.amount||0).toFixed(2);
   return '<tr><td><input type="checkbox" class="card-chk" value="'+esc(c.code)+'"></td>'+
    '<td style="font-family:monospace;font-size:12px">'+esc(c.code)+'</td>'+
    '<td>'+kindBadge+'</td><td>'+val+'</td><td>'+esc(c.batch||'')+'</td>'+
    '<td>'+(used?'<span class="badge red">已用</span>':'<span class="badge green">未用</span>')+'</td>'+
    '<td><button class="btn-ghost" style="color:var(--red);padding:1px 8px;font-size:11px" onclick="delCards([\''+esc(c.code)+'\'])">删除</button></td></tr>';
  }).join('');
  box.innerHTML = [
   '<div class="card"><h3 style="display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:6px">卡密中心 <span style="display:inline-flex;gap:6px;flex-wrap:wrap">'+
    '<button class="btn" onclick="openGenCards()">生成卡密</button>'+
    '<button class="btn" style="background:var(--amber,#f59e0b)" onclick="openGenModelQuotaCards()">生成模型额度卡</button>'+
    '<button class="btn-ghost" onclick="delCardsSelected()">批量删除</button>'+
   '</span></h3>'+
   '<div style="color:var(--muted);font-size:12px;margin-bottom:8px">模型额度卡：用户兑换后直接开通该模型额度包（不增加余额）。勾选后可批量删除（已用卡也可删）。</div>'+
   '<div class="table-wrap"><table><thead><tr><th style="width:28px"><input type="checkbox" onclick="cardSelAll(this.checked)"></th><th>卡密</th><th>类型</th><th>面额/额度</th><th>批次</th><th>状态</th><th>操作</th></tr></thead><tbody>'+
   (rows||'<tr><td colspan="7" style="text-align:center;color:var(--muted)">暂无卡密，点击右上角生成</td></tr>')+'</tbody></table></div></div>'
  ].join('');
 });
};
window.cardSelAll = function(checked){
 document.querySelectorAll('.card-chk').forEach(function(c){ c.checked = checked; });
};
window.delCards = function(codes){
 if(!codes || !codes.length){ toast('请选择要删除的卡密', false); return; }
 if(!confirm('确定删除 '+codes.length+' 张卡密？已用卡也会被永久删除。')) return;
 api('/api/admin/cards/delete', { method:'POST', body: { codes: codes } }).then(function(r){
  if(r.code===0){ toast(r.msg, true); loaders.cards(); } else toast(r.msg, false);
 });
};
window.delCardsSelected = function(){
 var codes = [];
 document.querySelectorAll('.card-chk:checked').forEach(function(c){ codes.push(c.value); });
 delCards(codes);
};
// ★ v1.299 生成模型额度卡
window.openGenModelQuotaCards = function(){
 api('/api/models').then(function(mr){
  var models = (mr&&mr.data)||[];
  var opts = models.map(function(m){
   var key = (m.providerId||0)+'::'+m.modelId;
   return '<option value="'+esc(key)+'">'+esc(m.displayName||m.modelId)+'（P'+(m.providerId||0)+'）</option>';
  }).join('');
  var html = [
   '<div class="form-row"><label>额度卡名称/批次</label><input id="mqBatch" class="input" placeholder="如：DS百万token-1220"></div>',
   '<div class="form-row"><label>绑定模型</label><select id="mqModel" class="input">'+opts+'</select></div>',
   '<div class="form-row"><label>额度（token）</label><input id="mqQuota" class="input" type="number" value="1000000"></div>',
   '<div class="form-row"><label>有效期（天，0=永久）</label><input id="mqDays" class="input" type="number" value="30"></div>',
   '<div class="form-row"><label>生成数量</label><input id="mqCount" class="input" type="number" value="1"></div>'
  ].join('');
  openModal('生成模型额度卡', html, function(){
   var mv = $('mqModel').value.split('::');
   var body = { kind:'model_quota', batch: $('mqBatch').value.trim(), providerId: parseInt(mv[0])||0, modelId: mv[1]||'', quotaTokens: parseInt($('mqQuota').value)||0, validDays: parseInt($('mqDays').value)||0, count: parseInt($('mqCount').value)||1 };
   api('/api/admin/gen-cards', { method:'POST', body: body }).then(function(r){
    if(r.code===0){ toast(r.msg, true); closeModal(); loaders.cards(); } else toast(r.msg, false);
   });
  });
 });
};

// ===== 启动 =====
// ★ v1.313 关键顺序：先拿角色 → 再应用壳（隐藏越权导航）→ 最后落地页面。
//   原来只做了「admin-only 元素隐藏」，但双壳导航是新的，必须调 applyShell()。
api('/api/auth/me').then(function(r){
 if(r.code === 0){
  var me = r.data;
  localStorage.setItem('qt_user', me.displayName || me.username || '');
  $('userInfo').textContent = me.displayName || me.username;
  setRole(me.role);          // ★ v1.313 记录角色，供 currentShell() 判定
  var isAdmin = me.role === 'admin';
  var isAgent = me.role === 'agent';
  // 权限菜单显示：管理员=admin-only全显示；代理=agent-only显示；普通用户=都隐藏
  var adminItems = document.querySelectorAll('.admin-only');
  for(var i=0;i<adminItems.length;i++){ adminItems[i].style.display = isAdmin ? '' : 'none'; }
  var agentItems = document.querySelectorAll('.agent-only');
  for(var j=0;j<agentItems.length;j++){ agentItems[j].style.display = (isAdmin || isAgent) ? '' : 'none'; }
  // ★ v1.313 应用双壳：管理员看到全部 33 项，普通用户只看到 14 项
  applyShell();
 } else { localStorage.removeItem('qt_token'); location.href='/login'; }
});
applyLang();
applyShell();  // ★ v1.313 立即先按缓存角色渲染一次，避免等接口时的闪烁
// ★ v1.313.7 键盘弹出时同步弹窗高度，保证保存按钮不被顶到屏幕外
(function(){
  var vv = window.visualViewport;
  if(!vv) return;
  var onResize = function(){ if(document.querySelector('.modal.show')) syncModalViewport(); };
  vv.addEventListener('resize', onResize);
  vv.addEventListener('scroll', onResize);
})();
// ★ v1.313.7 折叠组状态记忆：记住上次展开/收起的组，默认至少展开当前页所在组
(function(){
  var KEY = 'qt_nav_folds';
  var folds = document.querySelectorAll('.sidebar .nav-fold');
  if(!folds.length) return;
  var saved = {};
  try { saved = JSON.parse(localStorage.getItem(KEY) || '{}'); } catch(e) { saved = {}; }
  var hasSaved = Object.keys(saved).length > 0;
  folds.forEach(function(d){
    var t = d.querySelector('summary');
    var name = t ? (t.textContent || '').trim() : '';
    if(!name) return;
    if(hasSaved){ d.open = saved[name] !== false; }
    else { d.open = true; }   // 首次访问：全部展开，杜绝「整屏只剩标题」
    d.addEventListener('toggle', function(){
      try {
        var cur = JSON.parse(localStorage.getItem(KEY) || '{}');
        cur[name] = d.open;
        localStorage.setItem(KEY, JSON.stringify(cur));
      } catch(e) {}
    });
  });
  // ★ v1.313.7 兜底：当前页所在组必定展开，否则用户找不到自己在哪
  var act = document.querySelector('.sidebar nav a.active[data-page]');
  if(act){ var g = act.closest ? act.closest('.nav-fold') : null; if(g) g.open = true; }
})();
// ★ v1.313 双壳入口：?p=xxx 直接落地；否则默认首页
//   不再依赖 /dev 前缀判断壳（页面层已统一，壳由角色决定）
(function(){
  var m = /[?&]p=([^&]+)/.exec(location.search);
  var initial = m ? decodeURIComponent(m[1]) : 'dashboard';
  if (!document.getElementById('view-' + initial)) initial = 'dashboard';
  switchView(initial);
})();
"""
}