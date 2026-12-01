/**
 * assistant.js —— 小助手/嵌入应用浮动窗挂件（本地渲染胶水）。
 *
 * 用法：<script src="http://<host>/assistant.js?id=<assistantId>" data-token="<OAuth2 token>"></script>
 * 或先设置 window.SQLBOT_ACCESS_TOKEN = '<OAuth2 token>'。
 *
 * 前端不签名、不持有密钥——token 由宿主服务端经 OAuth2 授权码流程换取后传入。
 */
(function (global) {
  'use strict';

  var me = (function () {
    var scripts = document.querySelectorAll('script[src]');
    for (var i = 0; i < scripts.length; i++) {
      if (/assistant\.js(\?|$)/.test(scripts[i].src)) return scripts[i];
    }
    return null;
  })();

  if (!me) { console.error('[assistant.js] 未找到脚本标签'); return; }

  var query = me.src.split('?')[1] || '';
  var params = {};
  query.split('&').forEach(function (kv) {
    var p = kv.split('=');
    if (p.length === 2) params[decodeURIComponent(p[0])] = decodeURIComponent(p[1]);
  });

  var assistantId = params.id || '';
  var token = me.getAttribute('data-token') || global.SQLBOT_ACCESS_TOKEN || '';
  var baseUrl = me.getAttribute('data-base-url') || '';

  function loadCore(cb) {
    if (global.SqlbotEmbedded) { cb(global.SqlbotEmbedded); return; }
    var s = document.createElement('script');
    s.src = (baseUrl || new URL(me.src, location.href).origin) + '/xpack_static/sqlbot-embedded-core.js';
    s.onload = function () { cb(global.SqlbotEmbedded); };
    s.onerror = function () { cb(null); };
    document.head.appendChild(s);
  }

  loadCore(function (core) {
    if (!core) { console.error('[assistant.js] 核心脚本加载失败'); return; }
    if (!assistantId) { console.error('[assistant.js] 缺少 id 参数'); return; }
    if (!token) { console.error('[assistant.js] 缺少 data-token（OAuth2 授权后换到的 token）'); return; }
    core.mountFloating({
      embeddedId: assistantId,
      token: token,
      baseUrl: baseUrl,
      type: 0
    }).catch(function (e) {
      console.error('[assistant.js] 挂载失败:', e);
    });
  });
})(window);
