package com.qitong.gateway

/**
 * 后台 JS 第十一部分：★ v1.318.16 服务商「获取模型 → 手动测速 → 勾选 → 添加」弹窗
 *
 * 设计目标（用户诉求）：
 *   老行为：点「同步」直接把上游 /v1/models 全部模型写库并启用，既不知道哪些真能用，
 *           还会一次灌进上百个死模型（库里 648 条、启用 56 条）。
 *   新行为：先「获取」到弹窗（不入库）→ 逐个/批量手动测速看谁通 → 勾选要的 → 才写库。
 *
 * 交互约定（全部走已有 API，零新增依赖）：
 *   POST /api/providers/{id}/fetch-models   获取清单（不写库）
 *   POST /api/providers/{id}/probe-model    单模型探针测速（不写缓存不写库）
 *   POST /api/providers/{id}/add-models     按勾选批量添加
 */
object AdminJs11 {
  fun js(): String = """
// ===== ★ v1.318.16 获取模型弹窗（获取 → 测速 → 勾选 → 添加） =====
window.fmState = { providerId:0, providerName:'', models:[], busy:false };

window.fetchProviderModels = function(id){
  var p = (state.providers||[]).filter(function(x){ return x.id === id; })[0] || {};
  window.fmState = { providerId:id, providerName: p.name || ('P'+id), models:[], busy:false };
  openModal('📥 获取模型 · ' + esc(window.fmState.providerName),
    '<div style="text-align:center;color:var(--muted);padding:34px">正在向服务商拉取模型清单…</div>',
    null, { hideFooter:true });
  api('/api/providers/' + id + '/fetch-models', { method:'POST' }).then(function(r){
    if(r.code !== 0){ toast(r.msg || '获取失败', false); closeModal(); return; }
    var d = r.data || {};
    window.fmState.models = (d.models || []).map(function(m){
      return { modelId:m.modelId, displayName:m.displayName, contextWindow:m.contextWindow,
               exists:!!m.exists, isEnabled:!!m.isEnabled, checked:false,
               probed:false, ok:false, tips:'' };
    });
    toast(r.msg || ('获取到 ' + window.fmState.models.length + ' 个模型'), true);
    window.fmRender();
  });
};

window.fmRender = function(){
  var s = window.fmState;
  var list = s.models || [];
  var newCount = list.filter(function(m){ return !m.exists; }).length;
  var okCount = list.filter(function(m){ return m.probed && m.ok; }).length;
  var rows = list.map(function(m, i){
    var st = !m.probed ? '<span class="badge gray">未测</span>'
      : (m.ok ? '<span class="badge green">通</span>' : '<span class="badge red">不通</span>');
    var ex = m.exists
      ? '<span class="badge blue">已在库' + (m.isEnabled ? '' : '·停用') + '</span>'
      : '<span class="badge purple">新模型</span>';
    var chk = m.exists ? '' :
      '<input type="checkbox" class="fm-chk" data-i="' + i + '"' + (m.checked ? ' checked' : '') +
      ' onchange="fmToggle(' + i + ',this.checked)">';
    var btn = m.exists ? '<span style="color:var(--muted);font-size:12px">—</span>'
      : '<button class="btn-ghost btn-sm" onclick="fmProbe(' + i + ')">测速</button>';
    return '<tr><td>' + chk + '</td><td style="font-size:12px">' + esc(m.modelId) + '</td>' +
      '<td style="font-size:12px">' + esc(m.displayName || m.modelId) + '</td>' +
      '<td style="font-size:12px">' + (m.contextWindow || 4096) + '</td>' +
      '<td>' + ex + '</td><td class="fm-st">' + st + '</td>' +
      '<td style="font-size:12px;color:var(--muted)">' + esc(m.tips || '') + '</td>' +
      '<td>' + btn + '</td></tr>';
  }).join('');
  var html = [
    '<div class="action-bar" style="margin-bottom:8px">',
      '<button class="btn btn-sm" onclick="fmProbeAll()">🔍 全部测速（仅新模型）</button>',
      '<label style="display:flex;align-items:center;gap:4px;font-size:12px;color:var(--muted)"><input type="checkbox" id="fmChkAll" onchange="fmSelAll(this.checked)">全选新模型</label>',
      '<select id="fmQuick" class="input" style="width:170px;padding:5px 8px" onchange="fmQuickSel(this.value)">',
        '<option value="">快速选择…</option>',
        '<option value="ok">只选测速通的</option>',
        '<option value="none">全部取消</option>',
      '</select>',
      '<span style="color:var(--muted);font-size:12px">共 ' + list.length + ' 个，新模型 ' + newCount + ' 个，已测通 ' + okCount + ' 个</span>',
    '</div>',
    '<div class="table-wrap" style="max-height:52vh;overflow:auto"><table><thead><tr>',
      '<th style="width:30px"></th><th>模型 ID</th><th>显示名</th><th>上下文</th><th>状态</th><th>测速</th><th>说明</th><th>操作</th>',
    '</tr></thead><tbody>' + (rows || '<tr><td colspan="8" style="text-align:center;color:var(--muted)">上游没有返回任何模型</td></tr>') + '</tbody></table></div>',
    '<div style="margin-top:10px;display:flex;gap:8px;align-items:center">',
      '<button class="btn" onclick="fmAddSelected()">➕ 添加勾选的模型</button>',
      '<button class="btn-ghost" onclick="closeModal()">关闭</button>',
      '<span id="fmSelCount" style="font-size:12px;color:var(--muted)"></span>',
    '</div>'
  ].join('');
  $('modalBody').innerHTML = html;
  window.fmSelCount();
};

window.fmSelCount = function(){
  var s = window.fmState;
  var n = (s.models||[]).filter(function(m){ return !m.exists && m.checked; }).length;
  var el = $('fmSelCount');
  if(el) el.textContent = n > 0 ? ('已选 ' + n + ' 个待添加') : '请勾选要添加的模型（灰色「已在库」的不重复添加）';
};

window.fmToggle = function(i, on){
  if(!window.fmState.models[i]) return;
  window.fmState.models[i].checked = !!on;
  window.fmSelCount();
};

window.fmSelAll = function(on){
  (window.fmState.models||[]).forEach(function(m){ if(!m.exists) m.checked = !!on; });
  window.fmRender();
};

window.fmQuickSel = function(v){
  if(!v) return;
  (window.fmState.models||[]).forEach(function(m){
    if(m.exists) return;
    if(v === 'ok') m.checked = !!(m.probed && m.ok);
    if(v === 'none') m.checked = false;
  });
  window.fmRender();
};

window.fmPatchRow = function(i, st, tips){
  var s = window.fmState; var m = s.models[i]; if(!m) return;
  m.probed = true; m.ok = !!st; m.tips = tips || '';
  var tr = document.querySelectorAll('#modalBody tbody tr')[i];
  if(tr){
    var stCell = tr.querySelector('.fm-st');
    if(stCell) stCell.innerHTML = m.ok ? '<span class="badge green">通</span>' : '<span class="badge red">不通</span>';
    var cells = tr.querySelectorAll('td');
    if(cells && cells.length >= 7) cells[6].textContent = m.tips || '';
  }
  if(m.ok && !m.checked && !m.exists){ m.checked = true; var ck = tr ? tr.querySelector('.fm-chk') : null; if(ck) ck.checked = true; }
  window.fmSelCount();
};

window.fmProbe = function(i){
  var s = window.fmState; var m = s.models[i]; if(!m) return;
  var tr = document.querySelectorAll('#modalBody tbody tr')[i];
  var stCell = tr ? tr.querySelector('.fm-st') : null;
  if(stCell) stCell.innerHTML = '<span class="badge amber">测速中…</span>';
  api('/api/providers/' + s.providerId + '/probe-model', { method:'POST', body:{ modelId:m.modelId } }).then(function(r){
    if(r.code !== 0){ window.fmPatchRow(i, false, r.msg || '测速失败'); return; }
    var h = r.data || {};
    var tps = (h.tps||0) > 0 ? (Number(h.tps).toFixed(1) + 't/s ') : '';
    window.fmPatchRow(i, !!h.isHealthy, h.isHealthy ? ('正常 ' + tps + (h.totalMs||0) + 'ms') : (h.failReason || '不通'));
  });
};

window.fmProbeAll = function(){
  var s = window.fmState;
  var idx = [];
  (s.models||[]).forEach(function(m, i){ if(!m.exists) idx.push(i); });
  if(!idx.length){ toast('没有新模型需要测速', false); return; }
  toast('开始测速 ' + idx.length + ' 个新模型（串行，请稍候）', true);
  var k = 0;
  function next(){
    if(k >= idx.length){ toast('测速完成，已自动勾选测通的模型', true); window.fmSelCount(); return; }
    var i = idx[k++];
    var m = s.models[i];
    var tr = document.querySelectorAll('#modalBody tbody tr')[i];
    var stCell = tr ? tr.querySelector('.fm-st') : null;
    if(stCell) stCell.innerHTML = '<span class="badge amber">测速中…</span>';
    api('/api/providers/' + s.providerId + '/probe-model', { method:'POST', body:{ modelId:m.modelId } }).then(function(r){
      if(r.code !== 0){ window.fmPatchRow(i, false, r.msg || '测速失败'); }
      else {
        var h = r.data || {};
        var tps = (h.tps||0) > 0 ? (Number(h.tps).toFixed(1) + 't/s ') : '';
        window.fmPatchRow(i, !!h.isHealthy, h.isHealthy ? ('正常 ' + tps + (h.totalMs||0) + 'ms') : (h.failReason || '不通'));
      }
      setTimeout(next, 120);
    });
  }
  next();
};

window.fmAddSelected = function(){
  var s = window.fmState;
  var items = (s.models||[]).filter(function(m){ return !m.exists && m.checked; })
    .map(function(m){ return { modelId:m.modelId, displayName:m.displayName, contextWindow:m.contextWindow, isEnabled:true }; });
  if(!items.length){ toast('请先勾选要添加的模型', false); return; }
  toast('正在添加 ' + items.length + ' 个模型…', true);
  api('/api/providers/' + s.providerId + '/add-models', { method:'POST', body:{ items: items } }).then(function(r){
    if(r.code !== 0){ toast(r.msg || '添加失败', false); return; }
    toast(r.msg || '添加成功', true);
    closeModal();
    loaders.models();
    if(typeof loaders.providers === 'function') loaders.providers();
  });
};
"""
}
