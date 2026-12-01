/**
 * askdata 嵌入挂件核心（本地渲染胶水）。
 *
 * 职责：在指定容器创建 iframe 加载 askdata 问数页，通过 postMessage 把访问 token 传给 iframe。
 * 不在前端签名、不持有任何密钥——token 由宿主服务端经 OAuth2 授权码流程换取后传入。
 *
 * 全局暴露：window.SqlbotEmbedded = { mount(container, options), mountFloating(options) }
 * options:
 *   embeddedId  必填，应用 id
 *   token       必填，OAuth2 流程换到的 Sa-Token（Bearer）
 *   baseUrl     askdata 地址（缺省用脚本来源 origin）
 *   type        应用 type（缺省 4；决定前端用 'Embedded ' 还是 'Assistant ' 前缀）
 */
(function (global) {
  'use strict';

  function createIframe(container, opts, accessToken) {
    return new Promise(function (resolve, reject) {
      var iframe = document.createElement('iframe');
      iframe.style.width = '100%';
      iframe.style.height = '100%';
      iframe.style.border = '0';
      iframe.src = opts.baseUrl + '/#/assistant?id=' + encodeURIComponent(opts.embeddedId);
      var timer = setTimeout(function () { reject(new Error('iframe ready 超时')); }, 15000);

      function onMessage(e) {
        if (e.source !== iframe.contentWindow) return;
        var d = e.data;
        if (d && d.eventName === 'sqlbot_assistant_event' && d.ready) {
          clearTimeout(timer);
          window.removeEventListener('message', onMessage);
          iframe.contentWindow.postMessage({
            eventName: 'sqlbot_assistant_event',
            busi: 'certificate',
            messageId: String(opts.embeddedId),
            sqlbot_embedded_token: accessToken,
            type: opts.type == null ? 4 : opts.type
          }, '*');
          resolve(iframe);
        }
      }
      window.addEventListener('message', onMessage);
      container.appendChild(iframe);
    });
  }

  function inferBaseUrl(opts) {
    if (opts.baseUrl) return opts.baseUrl.replace(/\/$/, '');
    var scripts = document.querySelectorAll('script[src]');
    for (var i = 0; i < scripts.length; i++) {
      if (/sqlbot-embedded|assistant\.js/.test(scripts[i].src)) {
        var u = new URL(scripts[i].src, location.href);
        return u.origin;
      }
    }
    return location.origin;
  }

  /** 挂载到容器：token 必须由宿主服务端经 OAuth2 流程换好后传入，前端不签名。 */
  async function mount(container, options) {
    if (typeof container === 'string') container = document.querySelector(container);
    if (!container) throw new Error('挂载容器不存在');
    var opts = Object.assign({ embeddedId: '', token: '', baseUrl: '', type: 4 }, options || {});
    opts.baseUrl = inferBaseUrl(opts);
    if (!opts.embeddedId) throw new Error('缺少 embeddedId');
    if (!opts.token) throw new Error('缺少 token（需由宿主服务端经 OAuth2 授权码流程换取）');
    return createIframe(container, opts, opts.token);
  }

  /** 浮动窗：创建固定定位容器再挂载。 */
  async function mountFloating(options) {
    var opts = options || {};
    var box = document.createElement('div');
    box.style.cssText = 'position:fixed;right:24px;bottom:24px;width:380px;height:560px;' +
      'z-index:999999;background:#fff;border-radius:12px;box-shadow:0 8px 32px rgba(0,0,0,.18);overflow:hidden;';
    document.body.appendChild(box);
    try {
      await mount(box, opts);
      return box;
    } catch (e) {
      box.innerHTML = '<div style="padding:16px;color:#d54941;font-size:13px">嵌入加载失败：' +
        (e && e.message ? e.message : e) + '</div>';
      throw e;
    }
  }

  global.SqlbotEmbedded = { mount: mount, mountFloating: mountFloating };
})(window);
