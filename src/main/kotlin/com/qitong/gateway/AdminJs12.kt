package com.qitong.gateway

/**
 * 后台 JS 第十二部分：★ v1.318.17 「多key」独立管理页（位于「服务商」上面）
 *
 * 用户诉求：
 *   1. 服务商上面单独加一个「多key」入口 → 选某个服务商 → 进入后可单独添加 key；
 *   2. key 只能当前用户可看，其他用户无权限（后端按 owner_id 过滤，前端只展示自己的）；
 *   3. 每个 key 可设额度；有的有免费额度会自动更新（如日日新，按周期自动回血）；
 *   4. 通用积分池 / 专属池：周期额度 + 活动固定积分 + 5h 滚动窗口，全部可视化；
 *   5. 记录「用了多少」。
 */
object AdminJs12 {
  fun js(): String = """
// ===== ★ v1.318.17 多 key 管理页 =====
// ★ v1.318.18 服务商数据源改为 /api/multikey/providers（按「该用户可用」判定，普通用户也能拿到自己的服务商）
window.mkProviders = [];
window.mkState = { providerId: 0, tab: 'keys', keys: [], pools: [], usage: [], summary: {} };

loaders.multikey = function(){
  var box = $('view-multikey'); if(!box) return;
  box.innerHTML = '<div style="text-align:center;color:var(--muted);padding:40px">加载中...</div>';
  api('/api/multikey/providers').then(function(r){
    window.mkProviders = (r && r.data && r.data.providers) || [];
    // 之前选中的服务商已不可用（被删/无权限）→ 复位为全部
    var s = window.mkState;
    if (s.providerId && !window.mkProviders.some(function(p){ return p.id === s.providerId; })) s.providerId = 0;
    window.mkRender();
  });
};

window.mkReloadProviders = function(){
  api('/api/multikey/providers').then(function(r){
    window.mkProviders = (r && r.data && r.data.providers) || [];
    window.mkRender();
  });
};

window.mkRender = function(){
  var box = $('view-multikey'); if(!box) return;
  var s = window.mkState;
  var pvOpts = '<option value="0">全部服务商</option>' + (window.mkProviders || []).map(function(p){
    return '<option value="' + p.id + '"' + (s.providerId === p.id ? ' selected' : '') + '>' + esc(p.name) + ' (P' + (p.customId || p.id) + ')</option>';
  }).join('');
  var tabs = ['keys','pools','usage'].map(function(t){
    var label = t === 'keys' ? '多 Key 列表' : (t === 'pools' ? '积分池' : '用量记录');
    return '<button class="btn' + (s.tab === t ? '' : ' btn-ghost') + ' btn-sm" onclick="mkTab(\'' + t + '\')">' + label + '</button>';
  }).join(' ');
  var noPv = (window.mkProviders || []).length ? '' :
    '<div class="card" style="padding:12px;border-left:3px solid var(--amber,#f59e0b);font-size:12px;color:var(--muted);line-height:1.7">' +
      '当前没有任何「已启用」的服务商 —— 多 Key 必须挂在某个服务商下。<br>' +
      '① 请管理员到「服务商」页启用一个服务商；<br>' +
      '② 或自己到「服务商」页添加一个（会自动启用）。' +
      ' <button class="btn-ghost btn-sm" style="margin-left:6px" onclick="window.mkReloadProviders()">刷新</button>' +
    '</div>';
  box.innerHTML =
    '<div class="action-bar" style="flex-wrap:wrap;gap:8px">' +
      '<label style="font-size:12px;color:var(--muted)">选择服务商</label>' +
      '<select id="mkProvider" class="input" style="width:220px" onchange="mkPickProvider(this.value)">' + pvOpts + '</select>' +
      '<button class="btn" onclick="mkEditKey(0)">+ 添加 Key</button>' +
      '<button class="btn-ghost" onclick="mkEditPool(0)" style="color:var(--cyan)">+ 新建积分池</button>' +
      '<span style="flex:1"></span>' + tabs +
    '</div>' +
    noPv +
    '<div id="mkBody"><div style="text-align:center;color:var(--muted);padding:30px">加载中…</div></div>';
  window.mkReload();
};

window.mkTab = function(t){ window.mkState.tab = t; window.mkRender(); };

window.mkPickProvider = function(v){ window.mkState.providerId = parseInt(v) || 0; window.mkReload(); };

window.mkReload = function(){
  var s = window.mkState;
  var body = $('mkBody'); if(!body) return;
  if(s.tab === 'keys'){
    api('/api/multikey/keys' + (s.providerId ? '?providerId=' + s.providerId : '')).then(function(r){
      s.keys = (r && r.data && r.data.keys) || [];
      window.mkDrawKeys();
    });
  } else if(s.tab === 'pools'){
    api('/api/multikey/pools').then(function(r){
      s.pools = (r && r.data && r.data.pools) || [];
      window.mkDrawPools();
    });
  } else {
    api('/api/multikey/usage?limit=150').then(function(r){
      var d = (r && r.data) || {};
      s.usage = d.usage || []; s.summary = d.summary || {};
      window.mkDrawUsage();
    });
  }
};

function mkNum(v, d){
  if(v === undefined || v === null || isNaN(v)) return '0';
  var n = Number(v);
  if(Math.abs(n) >= 1000000) return (n / 1000000).toFixed(4) + 'M';
  if(Math.abs(n) >= 1000) return n.toFixed(2);
  return (Math.round(n * 10000) / 10000).toString();
}
function mkTime(ms){
  if(!ms) return '—';
  var d = new Date(Number(ms));
  if(isNaN(d.getTime())) return '—';
  return (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2);
}
function mkPct(used, total){
  if(!total || total <= 0) return 100;
  return Math.max(0, Math.min(100, ((total - used) / total) * 100));
}
function mkBar(pct){
  var p = Math.round(pct * 10) / 10;
  return '<div style="height:6px;background:var(--inset);border-radius:4px;overflow:hidden;margin-top:4px">' +
    '<div style="height:100%;width:' + p + '%;background:linear-gradient(90deg,var(--primary),var(--cyan))"></div></div>';
}

window.mkDrawKeys = function(){
  var s = window.mkState;
  var body = $('mkBody'); if(!body) return;
  function pname(id){ var p = (window.mkProviders || []).filter(function(x){ return x.id === id; })[0]; return p ? p.name : ('P' + id); }
  var rows = s.keys.map(function(k){
    var q = k.quotaUnlimited
      ? '<span class="badge gray">不限</span>'
      : ('<b>' + mkNum(k.quotaUsed) + '</b> / ' + mkNum(k.quotaTotal) + ' <span style="color:var(--muted);font-size:11.5px">剩 ' + mkNum(k.quotaRemain) + '</span>' + mkBar(mkPct(k.quotaUsed, k.quotaTotal)));
    var w = (k.windowLimit > 0)
      ? (mkNum(k.windowRemain) + ' / ' + mkNum(k.windowLimit) + ' <span style="color:var(--muted);font-size:11.5px">' + mkPct(k.windowUsed, k.windowLimit).toFixed(1) + '%</span>' + (k.windowResetAt ? '<div style="font-size:11.5px;color:var(--muted)">重置 ' + mkTime(k.windowResetAt) + '</div>' : '') + mkBar(mkPct(k.windowUsed, k.windowLimit)))
      : '<span style="color:var(--muted)">—</span>';
    var cyc = (k.refreshCycle || '') === '' ? (k.autoFree ? '自动回血' : '不刷新')
      : ({daily:'每日', weekly:'每周', monthly:'每月'}[k.refreshCycle] || k.refreshCycle) + (k.autoFree ? ' · 免费自动更新' : '');
    return '<tr>' +
      '<td><b>' + esc(k.label || ('Key #' + k.id)) + '</b><div style="font-size:11.5px;color:var(--muted)">' + esc(pname(k.providerId)) + '</div></td>' +
      '<td style="font-family:monospace;font-size:12px">' + esc(k.keyMask || k.apiKey) + '</td>' +
      '<td style="min-width:150px">' + q + '</td>' +
      '<td style="min-width:150px">' + w + '</td>' +
      '<td style="font-size:12px">' + esc(cyc) + (k.periodResetAt ? '<div style="font-size:11.5px;color:var(--muted)">下次 ' + mkTime(k.periodResetAt) + '</div>' : '') + '</td>' +
      '<td>' + (k.enabled ? '<span class="badge green">启用</span>' : '<span class="badge gray">停用</span>') + '</td>' +
      '<td style="font-size:11.5px;color:var(--muted)">' + (k.lastUsedAt ? mkTime(k.lastUsedAt) : '未使用') + (k.lastError ? '<div style="color:var(--red)">' + esc(k.lastError) + '</div>' : '') + '</td>' +
      '<td>' + (k.canEdit
        ? '<button class="btn-ghost btn-sm" onclick="mkEditKey(' + k.id + ')">编辑</button> ' +
          '<button class="btn-ghost btn-sm" onclick="mkResetKey(' + k.id + ')">重置用量</button> ' +
          '<button class="btn-ghost btn-sm" style="color:var(--red)" onclick="mkDelKey(' + k.id + ')">删除</button>'
        : '<span style="color:var(--muted);font-size:11.5px">无权操作</span>') + '</td>' +
      '</tr>';
  }).join('');
  body.innerHTML =
    '<div class="card"><div class="table-wrap"><table><thead><tr>' +
    '<th>名称 / 服务商</th><th>Key（已脱敏）</th><th>额度（已用 / 总额）</th><th>5h 窗口</th><th>刷新周期</th><th>状态</th><th>最近使用</th><th>操作</th>' +
    '</tr></thead><tbody>' + rows +
    (s.keys.length ? '' : '<tr><td colspan="8" style="text-align:center;color:var(--muted);padding:26px">还没有多 Key，点上方「+ 添加 Key」创建（仅你自己可见）</td></tr>') +
    '</tbody></table></div></div>' +
    '<div style="font-size:11.5px;color:var(--muted);padding:8px 4px">说明：多 Key 优先于服务商默认 Key 被调用；额度用完自动跳过该 Key 换下一条线路 / 下一个模型。Key 归属本人，其他用户看不到也改不了。</div>';
};

window.mkDrawPools = function(){
  var s = window.mkState;
  var body = $('mkBody'); if(!body) return;
  var cards = s.pools.map(function(p){
    var pct = p.windowLimit > 0 ? p.windowPct : 100;
    var title = p.poolType === 'general' ? '通用积分池' : '专属池';
    var scope = p.poolType === 'general'
      ? '所有 Free 模型可用'
      : ('匹配模型：' + (p.modelPattern || '（未配置）'));
    return '<div class="card" style="padding:14px;margin-bottom:12px">' +
      '<div style="display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap">' +
        '<div><b style="font-size:14px">' + esc(p.name || title) + '</b> <span class="badge ' + (p.poolType === 'general' ? 'blue' : 'purple') + '">' + title + '</span> ' +
        '<span class="badge ' + (p.enabled ? 'green' : 'gray') + '">' + (p.enabled ? '启用' : '停用') + '</span>' +
        '<div style="font-size:11.5px;color:var(--muted);margin-top:3px">' + esc(scope) + '</div></div>' +
        '<div><button class="btn-ghost btn-sm" onclick="mkEditPool(' + p.id + ')">编辑</button> ' +
        '<button class="btn-ghost btn-sm" style="color:var(--red)" onclick="mkDelPool(' + p.id + ')">删除</button></div>' +
      '</div>' +
      '<div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(190px,1fr));gap:10px;margin-top:12px">' +
        '<div style="background:var(--inset);border-radius:8px;padding:10px"><div style="font-size:11.5px;color:var(--muted)">周期刷新 · 本周余额</div>' +
          '<div style="font-size:15px;font-weight:600">' + mkNum(p.periodRemain) + '</div>' +
          '<div style="font-size:11.5px;color:var(--muted)">已用 ' + mkNum(p.periodUsed) + ' / 周额度 ' + mkNum(p.periodQuota) + '</div></div>' +
        '<div style="background:var(--inset);border-radius:8px;padding:10px"><div style="font-size:11.5px;color:var(--muted)">5h 窗口可用</div>' +
          '<div style="font-size:15px;font-weight:600">' + (p.windowLimit > 0 ? (mkNum(p.windowRemain) + ' / ' + mkNum(p.windowLimit)) : '不限') + '</div>' +
          '<div style="font-size:11.5px;color:var(--muted)">' + pct.toFixed(1) + '%</div>' + (p.windowLimit > 0 ? mkBar(pct) : '') +
          '<div style="font-size:11.5px;color:var(--muted);margin-top:3px">5h窗口重置: ' + mkTime(p.windowResetAt) + '</div></div>' +
        '<div style="background:var(--inset);border-radius:8px;padding:10px"><div style="font-size:11.5px;color:var(--muted)">下次重置</div>' +
          '<div style="font-size:14px">' + mkTime(p.periodResetAt) + '</div>' +
          '<div style="font-size:11.5px;color:var(--muted)">周期：' + esc(({daily:'每日',weekly:'每周',monthly:'每月'}[p.refreshCycle] || p.refreshCycle)) + '</div></div>' +
        '<div style="background:var(--inset);border-radius:8px;padding:10px"><div style="font-size:11.5px;color:var(--muted)">活动固定积分</div>' +
          '<div style="font-size:15px;font-weight:600">' + mkNum(p.activityRemain) + '</div>' +
          '<div style="font-size:11.5px;color:var(--muted)">已用 ' + mkNum(p.activityUsed) + ' / 总额 ' + mkNum(p.activityCredits) + '</div></div>' +
      '</div>' +
    '</div>';
  }).join('');
  body.innerHTML = cards +
    (s.pools.length ? '' : '<div class="card" style="text-align:center;color:var(--muted);padding:26px">还没有积分池，点「+ 新建积分池」创建（可用 1 个通用池 + 多个专属池）</div>') +
    '<div class="card" style="padding:12px;font-size:11.5px;color:var(--muted);line-height:1.7">' +
      '扣减顺序（对齐平台积分体系）：<b>Flash-lite 类模型</b> = 专属池周期 → 通用池周期 → 通用池活动固定；<b>其他模型</b> = 通用池周期 → 活动固定。' +
      '所有扣减同样受各池 5h 滚动窗口额度约束，某池到上限自动暂停并转下一池。' +
    '</div>';
};

window.mkDrawUsage = function(){
  var s = window.mkState;
  var body = $('mkBody'); if(!body) return;
  var rows = s.usage.map(function(u){
    return '<tr><td style="font-size:11.5px;color:var(--muted)">' + mkTime(u.createdAt) + '</td>' +
      '<td style="font-size:12px">' + esc(u.modelId) + '</td>' +
      '<td style="font-size:12px">P' + u.providerId + (u.keyId ? ' · Key#' + u.keyId : ' · 主 Key') + '</td>' +
      '<td style="font-size:12px">' + u.tokens + '</td>' +
      '<td style="font-size:12px"><b>' + mkNum(u.credits) + '</b></td>' +
      '<td style="font-size:11.5px;color:var(--muted)">' + esc(u.source) + '</td>' +
      '<td style="font-size:11.5px;color:var(--muted)">' + esc(u.ownerId === 0 ? '系统' : ('用户 ' + u.ownerId)) + '</td></tr>';
  }).join('');
  body.innerHTML =
    '<div class="card"><div class="table-wrap"><table><thead><tr><th>时间</th><th>模型</th><th>来源</th><th>tokens</th><th>扣减积分</th><th>扣自</th><th>归属</th></tr></thead><tbody>' +
    rows + (s.usage.length ? '' : '<tr><td colspan="7" style="text-align:center;color:var(--muted);padding:26px">暂无用量记录</td></tr>') +
    '</tbody></table></div></div>';
};

window.mkEditKey = function(id, _retry){
  var s = window.mkState;
  var it = (s.keys || []).filter(function(x){ return x.id === id; })[0] || {};
  // ★ v1.318.18 去掉「必须先在上方选好服务商」的硬拦：弹窗里就能选服务商
  // ★ v1.318.19 服务商列表未加载 / 为空时不再直接拦人，先自动拉一次再开弹窗（避免用户停在空下拉上干瞪眼）
  var pvs = window.mkProviders || [];
  if(!id && !pvs.length && !_retry){
    api('/api/multikey/providers').then(function(r){
      window.mkProviders = (r && r.data && r.data.providers) || [];
      if(!window.mkProviders.length){ toast('还没有可挂 Key 的服务商：请先到「服务商」页添加一个', false); return; }
      window.mkEditKey(id, true);
    });
    return;
  }
  if(!id && !pvs.length){
    toast('还没有可挂 Key 的服务商：请先到「服务商」页添加一个', false);
    return;
  }
  var defPv = id ? it.providerId : (s.providerId || (pvs[0] ? pvs[0].id : 0));
  var pvOpts = pvs.map(function(p){
    var sel = (p.id === defPv) ? ' selected' : '';
    return '<option value="' + p.id + '"' + sel + '>' + esc(p.name) + ' (P' + (p.customId || p.id) + ')</option>';
  }).join('');
  if(id && it.providerId && !pvs.some(function(p){ return p.id === it.providerId; })){
    pvOpts = '<option value="' + it.providerId + '" selected>P' + it.providerId + '（当前服务商）</option>' + pvOpts;
  }
  var cyc = it.refreshCycle || '';
  var cycOpts = [['','不刷新'],['daily','每日刷新'],['weekly','每周刷新'],['monthly','每月刷新']].map(function(o){
    return '<option value="' + o[0] + '"' + (cyc === o[0] ? ' selected' : '') + '>' + o[1] + '</option>';
  }).join('');
  var html =
    '<div class="form-row"><label>所属服务商 *</label><select id="mkFProvider" class="input">' + pvOpts + '</select></div>' +
    '<div class="form-row"><label>备注名（便于识别）</label><input id="mkFLabel" class="input" value="' + esc(it.label || '') + '" placeholder="如：日日新-免费额度"></div>' +
    '<div class="form-row"><label>API Key' + (id ? '（留空保持不变）' : ' *') + '</label><input id="mkFKey" class="input" value="" placeholder="' + (id ? it.keyMask || '**** 已隐藏 ****' : 'sk-...') + '"></div>' +
    '<div class="form-row"><label>总额度（积分；0 = 不限）</label><input id="mkFQuota" class="input" type="number" value="' + (it.quotaTotal || 0) + '"></div>' +
    '<div class="form-row"><label>5h 窗口额度（0 = 不限）</label><input id="mkFWin" class="input" type="number" value="' + (it.windowLimit || 0) + '"></div>' +
    '<div class="form-row"><label>刷新周期（免费额度自动更新）</label><select id="mkFCycle" class="input">' + cycOpts + '</select>' +
      '<label style="display:flex;align-items:center;gap:5px;margin-top:6px"><input type="checkbox" id="mkFAuto"' + (it.autoFree ? ' checked' : '') + '>免费额度自动更新（每周期自动回血，如日日新免费额度）</label>' +
      '<small style="color:var(--muted)">开启后到达周期边界会自动把已用额度归零</small></div>' +
    '<div class="form-row"><label><input type="checkbox" id="mkFEnabled"' + (it.enabled !== false ? ' checked' : '') + '>启用该 Key</label></div>';
  openModal(id ? '编辑多 Key' : '添加多 Key', html, function(){
    var body = {
      id: id || 0,
      providerId: parseInt($('mkFProvider').value) || 0,
      label: $('mkFLabel').value.trim(),
      apiKey: $('mkFKey').value.trim(),
      quotaTotal: parseFloat($('mkFQuota').value) || 0,
      windowLimit: parseFloat($('mkFWin').value) || 0,
      refreshCycle: $('mkFCycle').value,
      autoFree: $('mkFAuto').checked,
      enabled: $('mkFEnabled').checked
    };
    if(!body.providerId){ toast('请先在弹窗里选择所属服务商', false); return; }
    if(!id && !body.apiKey){ toast('请填写 API Key', false); return; }
    api('/api/multikey/keys', { method:'POST', body: JSON.stringify(body) }).then(function(r){
      if(r && r.code === 0){ toast(r.msg || '已保存', true); closeModal(); window.mkReloadProviders(); }
      else toast((r && r.msg) || '保存失败', false);
    });
  });
};

window.mkResetKey = function(id){
  if(!confirm('重置该 Key 的已用额度与 5h 窗口用量？')) return;
  api('/api/multikey/keys/' + id + '/reset', { method:'POST' }).then(function(r){
    if(r && r.code === 0){ toast('已重置', true); window.mkReload(); } else toast((r && r.msg) || '失败', false);
  });
};

window.mkDelKey = function(id){
  if(!confirm('删除该 Key？删除后无法恢复')) return;
  api('/api/multikey/keys/' + id, { method:'DELETE' }).then(function(r){
    if(r && r.code === 0){ toast('已删除', true); window.mkReload(); } else toast((r && r.msg) || '失败', false);
  });
};

window.mkEditPool = function(id){
  var s = window.mkState;
  var it = (s.pools || []).filter(function(x){ return x.id === id; })[0] || {};
  var type = it.poolType || 'general';
  var html =
    '<div class="form-row"><label>积分池名称 *</label><input id="mkPName" class="input" value="' + esc(it.name || '通用积分池') + '"></div>' +
    '<div class="form-row"><label>类型</label><select id="mkPType" class="input">' +
      '<option value="general"' + (type === 'general' ? ' selected' : '') + '>通用积分池（所有 Free 模型可用）</option>' +
      '<option value="dedicated"' + (type === 'dedicated' ? ' selected' : '') + '>专属池（按模型匹配，仅 Flash-lite 类模型先用）</option>' +
    '</select></div>' +
    '<div class="form-row"><label>匹配模型（逗号分隔关键字，专属池用）</label><input id="mkPPattern" class="input" value="' + esc(it.modelPattern || '') + '" placeholder="如：flash-lite, glm-4-flash"></div>' +
    '<div class="form-row"><label>周期额度（周额）</label><input id="mkPPeriod" class="input" type="number" value="' + (it.periodQuota || 0) + '"></div>' +
    '<div class="form-row"><label>活动固定积分</label><input id="mkPActivity" class="input" type="number" value="' + (it.activityCredits || 0) + '"></div>' +
    '<div class="form-row"><label>5h 窗口额度（0 = 不限）</label><input id="mkPWin" class="input" type="number" value="' + (it.windowLimit || 0) + '"></div>' +
    '<div class="form-row"><label>刷新周期</label><select id="mkPCycle" class="input">' +
      [['weekly','每周'],['daily','每日'],['monthly','每月']].map(function(o){
        return '<option value="' + o[0] + '"' + ((it.refreshCycle || 'weekly') === o[0] ? ' selected' : '') + '>' + o[1] + '</option>';
      }).join('') + '</select></div>' +
    '<div class="form-row"><label><input type="checkbox" id="mkPEnabled"' + (it.enabled !== false ? ' checked' : '') + '>启用该积分池</label></div>';
  openModal(id ? '编辑积分池' : '新建积分池', html, function(){
    var body = {
      id: id || 0,
      name: $('mkPName').value.trim() || '积分池',
      poolType: $('mkPType').value,
      modelPattern: $('mkPPattern').value.trim(),
      periodQuota: parseFloat($('mkPPeriod').value) || 0,
      activityCredits: parseFloat($('mkPActivity').value) || 0,
      windowLimit: parseFloat($('mkPWin').value) || 0,
      refreshCycle: $('mkPCycle').value,
      enabled: $('mkPEnabled').checked
    };
    api('/api/multikey/pools', { method:'POST', body: JSON.stringify(body) }).then(function(r){
      if(r && r.code === 0){ toast(r.msg || '已保存', true); closeModal(); window.mkTab('pools'); }
      else toast((r && r.msg) || '保存失败', false);
    });
  });
};

window.mkDelPool = function(id){
  if(!confirm('删除该积分池？')) return;
  api('/api/multikey/pools/' + id, { method:'DELETE' }).then(function(r){
    if(r && r.code === 0){ toast('已删除', true); window.mkReload(); } else toast((r && r.msg) || '失败', false);
  });
};
""";
}
