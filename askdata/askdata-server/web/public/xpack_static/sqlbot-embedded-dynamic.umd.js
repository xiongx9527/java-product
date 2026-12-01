/**
 * sqlbot-embedded-dynamic.umd.js —— 页面嵌入应用挂件（本地实现）
 *
 * 契约：脚本加载后暴露全局 sqlbot_embedded_handler，宿主调用：
 *     sqlbot_embedded_handler.mounted('<selector>', { embeddedId: '<id>', token: '<OAuth2 token>' })
 *   在匹配容器内渲染问数 UI。token 由宿主服务端经 OAuth2 授权码流程换取，前端不持有密钥。
 *
 * 依赖：同目录 sqlbot-embedded-core.js（本脚本自动加载）。
 */
(function (global) {
  'use strict';

  function loadCore(cb) {
    if (global.SqlbotEmbedded) { cb(global.SqlbotEmbedded); return; }
    var s = document.createElement('script');
    s.src = (function () {
      var scripts = document.querySelectorAll('script[src]');
      for (var i = 0; i < scripts.length; i++) {
        if (/sqlbot-embedded-dynamic/.test(scripts[i].src)) {
          return scripts[i].src.replace('sqlbot-embedded-dynamic.umd.js', 'sqlbot-embedded-core.js');
        }
      }
      return 'xpack_static/sqlbot-embedded-core.js';
    })();
    s.onload = function () { cb(global.SqlbotEmbedded); };
    s.onerror = function () { cb(null); };
    document.head.appendChild(s);
  }

  var handler = {
    mounted: function (selector, options) {
      loadCore(function (core) {
        if (!core) {
          var el = typeof selector === 'string' ? document.querySelector(selector) : selector;
          if (el) el.innerHTML = '<div style="color:#d54941;padding:16px">嵌入核心脚本加载失败</div>';
          return;
        }
        var opts = Object.assign({}, options || {});
        // 支持宿主在容器上以 data-embedded-id / data-token 提供配置
        var el = typeof selector === 'string' ? document.querySelector(selector) : selector;
        if (el && el.dataset) {
          if (!opts.embeddedId && el.dataset.embeddedId) opts.embeddedId = el.dataset.embeddedId;
          if (!opts.token && el.dataset.token) opts.token = el.dataset.token;
        }
        core.mount(el, opts).catch(function (e) {
          if (el) el.innerHTML = '<div style="color:#d54941;padding:16px">嵌入加载失败：' +
            (e && e.message ? e.message : e) + '</div>';
        });
      });
    }
  };

  global.sqlbot_embedded_handler = handler;
  // 标记就绪，供宿主轮询 setInterval 检测
  handler.mounted = handler.mounted;
  handler.version = 'local-1.0';
})(window);
