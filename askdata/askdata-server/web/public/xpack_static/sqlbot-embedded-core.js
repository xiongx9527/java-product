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
 *   width       挂载容器宽度（缺省 100%，占满宿主容器）
 *   height      挂载容器高度（缺省 100%，占满宿主容器）
 *   center      挂载容器是否水平居中（缺省 false）
 */
(function (global) {
  'use strict';

  function createIframe(container, opts, accessToken) {
    return new Promise(function (resolve, reject) {
      var iframe = document.createElement('iframe');
      iframe.style.width = '100%';
      iframe.style.height = '100%';
      iframe.style.border = '0';
      // history=false：OAuth2 授权进入的嵌入页面不显示左侧历史会话列表
      iframe.src = opts.baseUrl + '/#/assistant?id=' + encodeURIComponent(opts.embeddedId) + '&history=false';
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
    // 容器尺寸由宿主 CSS 决定（如 height:100vh / 680px / flex:1）；iframe 始终 100% 占满容器。
    // 只有当调用方显式传 width/height 时才覆盖，避免把 height:100vh 改成 100% 导致父级无高度时塌陷。
    if (opts.width) container.style.width = opts.width;
    if (opts.height) container.style.height = opts.height;
    if (opts.center) {
      container.style.marginLeft = 'auto';
      container.style.marginRight = 'auto';
      container.style.display = 'block';
    }
    return createIframe(container, opts, opts.token);
  }

  /** 浮动容器：创建固定定位容器再挂载。缺省 100% 宽 + 满屏高 + 居中（真正占满），可传 width/height/center:false 覆盖。 */
  async function mountFloating(options) {
    var opts = options || {};
    var box = document.createElement('div');
    box.style.cssText = 'position:fixed;z-index:999999;background:#fff;' +
      'box-shadow:0 8px 32px rgba(0,0,0,.18);overflow:hidden;';
    if (opts.center !== false) {
      // 缺省：真正占满视口（100% 宽，无上限）+ 水平居中
      box.style.left = '0';
      box.style.top = '0';
      box.style.width = opts.width || '100%';
      box.style.height = opts.height || '100vh';
    } else {
      // 右下角固定尺寸浮动窗
      box.style.right = opts.right || '24px';
      box.style.bottom = opts.bottom || '24px';
      box.style.width = opts.width || '380px';
      box.style.height = opts.height || '560px';
    }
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
