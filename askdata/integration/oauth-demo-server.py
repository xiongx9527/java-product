#!/usr/bin/env python3
"""
OAuth 2.0 演示服务（本地）：4 个 demo 统一走授权码流程，授权后直接显示纯问数面板（无菜单）。

流程：
  1. 打开 /demo/1..4 → 直接 302 到 askdata OAuth2 授权页
  2. 用户在 askdata 内嵌登录页输账密/扫码登录
  3. askdata 302 回 /callback?code=xxx
  4. 本服务用 code + app_secret 换 token（client_secret 不暴露给浏览器）
  5. 返回纯问数面板 iframe（全屏、无宿主标题/菜单），token 注入后自动渲染

4 个 demo 的区分仅在授权完成后的面板形态（由 URL 参数 mode 控制）：
  panel(整块) / float(浮动) / iframe(直连) / legacy(说明)
  本服务统一用全屏 iframe 渲染 /assistant 问数页（无菜单），因为 4 种形态的问数 UI 相同。

前提：
  - askdata ASKDATA_OAUTH_ENABLED=true
  - 应用 075 的 oauth_redirect_uri = http://127.0.0.1:9099/callback
"""

import json
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer

ASKDATA = "http://127.0.0.1:19528"
CLIENT_ID = "9a037cee2e2d4185b51b3252eb238299"      # 应用 075 的 app_id
CLIENT_SECRET = "450153f539e5b7f5291cf88045e4a8675ca0b0412163a683"  # 应用 075 的 app_secret
REDIRECT_URI = "http://127.0.0.1:9099/callback"
EMBEDDED_ID = "204818400600075"
PORT = 9099

DEMOS = {
    "1": "小助手 · 浮动窗",
    "2": "嵌入应用 · 整块面板",
    "3": "嵌入应用 · iframe 直连",
    "4": "嵌入应用 · 传统挂件",
}


def exchange_code_for_token(code):
    data = urllib.parse.urlencode({
        "grant_type": "authorization_code",
        "code": code,
        "redirect_uri": REDIRECT_URI,
        "client_id": CLIENT_ID,
        "client_secret": CLIENT_SECRET,
    }).encode()
    req = urllib.request.Request(ASKDATA + "/api/v1/oauth/token", data=data)
    with urllib.request.urlopen(req, timeout=10) as resp:
        return json.loads(resp.read().decode())


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        if path == "/":
            links = "".join(
                '<p><a href="/demo/%s">Demo %s · %s（OAuth2 登录 → 问数）</a></p>' % (k, k, v)
                for k, v in DEMOS.items()
            )
            self._html("<h1>OAuth 2.0 演示</h1>" + links)

        elif path.startswith("/demo/"):
            key = path.rsplit("/", 1)[-1]
            name = DEMOS.get(key, "Demo")
            state = "demo-" + key
            params = urllib.parse.urlencode({
                "client_id": CLIENT_ID,
                "redirect_uri": REDIRECT_URI,
                "response_type": "code",
                "state": state,
                "scope": "read",
                "style": "compact",
            })
            # 直接跳 OAuth2 授权页（用户会看到 askdata 登录）
            self._redirect(ASKDATA + "/api/v1/oauth/authorize?" + params)

        elif path == "/callback":
            qs = urllib.parse.parse_qs(parsed.query)
            code = qs.get("code", [None])[0]
            state = qs.get("state", [""])[0]
            if not code:
                self._html("<h3>授权失败</h3><p>未收到授权码：" + self.path + "</p>")
                return
            try:
                resp = exchange_code_for_token(code)
                # 兼容全局 Result 包装 {code:0,data:{access_token:...}} 与裸响应
                payload = resp.get("data") if isinstance(resp.get("data"), dict) else resp
                token = payload.get("access_token")
                if not token:
                    raise RuntimeError(str(resp))
            except Exception as e:
                self._html("<h3>换 token 失败</h3><p>" + str(e) + "</p>")
                return
            # 弹窗模式：把 token 回传给父页面（宿主 demo），由父页面在原页面局部挂载问数面板，
            # 宿主自己的业务页面不离开。无 opener 时（直接访问）兜底渲染独立面板。
            self._post_to_opener(token, state)

        else:
            self._html("<h3>404</h3>")

    def _post_to_opener(self, token, state):
        """授权成功：postMessage 回传宿主页面。iframe 场景用 parent，弹窗场景用 opener。"""
        page = """<!DOCTYPE html><html><head><meta charset="utf-8"><title>授权完成</title></head><body>
<p>授权完成，正在返回…</p>
<script>
(function(){
  var msg = {type:'oauth_done', token:%s, state:%s};
  // iframe 内嵌场景：parent 就是宿主页面（局部刷新，宿主页面不跳转）
  if (window.parent && window.parent !== window) {
    window.parent.postMessage(msg, '*');
  } else if (window.opener) {
    // 弹窗场景兜底
    window.opener.postMessage(msg, '*');
    window.close();
  } else {
    document.body.innerText = '授权完成（无宿主页面可回传）';
  }
})();
</script></body></html>""" % (json.dumps(token), json.dumps(state))
        self._html_raw(page)

    def _render_panel(self, token, state):
        """授权后按原 demo 形态渲染问数面板（无菜单），4 种形态容器样式不同。"""
        key = state.replace("demo-", "")
        label = DEMOS.get(key, "问数")
        # 4 种形态：1 浮动窗 / 2 整块面板 / 3 iframe 全屏 / 4 传统卡片
        styles = {
            "1": "position:fixed;right:24px;bottom:24px;width:380px;height:560px;border-radius:12px;box-shadow:0 8px 32px rgba(0,0,0,.18)",
            "2": "position:fixed;top:0;right:0;bottom:0;width:520px;border-left:1px solid #e4e7ed",
            "3": "position:fixed;inset:0",
            "4": "position:fixed;left:50%%;top:50%%;transform:translate(-50%%,-50%%);width:520px;height:600px;border:1px solid #e4e7ed;border-radius:8px",
        }
        style = styles.get(key, styles["3"])
        mount = "mountFloating" if key == "1" else "mount"
        page = """<!DOCTYPE html><html lang="zh"><head><meta charset="utf-8">
<title>%s · 问数</title>
<style>
  html,body{margin:0;padding:0;height:100%%;overflow:hidden;font-family:sans-serif}
  #panel{%s}
  #panel iframe{width:100%%;height:100%%;border:0}
</style></head><body>
<div id="panel" style="%s"></div>
<script src="%s/xpack_static/sqlbot-embedded-core.js"></script>
<script>
window.SqlbotEmbedded.%s('#panel', {
  embeddedId: '%s', token: '%s', baseUrl: '%s', type: 4
}).catch(function(e){ document.getElementById('panel').innerText='挂载失败: '+e.message; });
</script></body></html>""" % (label, "#panel-placeholder", style, ASKDATA, mount, EMBEDDED_ID, token, ASKDATA)
        # 去掉占位样式定义里的重复（#panel 已在内联 style 设置）
        page = page.replace("  #panel{#panel-placeholder}\n", "")
        self._html_raw(page)

    def _html(self, body):
        self._html_raw("<!DOCTYPE html><html lang='zh'><head><meta charset='utf-8'><title>OAuth Demo</title></head><body>" + body + "</body></html>")

    def _html_raw(self, page):
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.end_headers()
        self.wfile.write(page.encode())

    def _redirect(self, url):
        self.send_response(302)
        self.send_header("Location", url)
        self.end_headers()

    def log_message(self, fmt, *args):
        line = "[oauth-demo] " + (fmt % args)
        print(line, flush=True)
        try:
            with open("/tmp/oauth-demo-access.log", "a", encoding="utf-8") as f:
                f.write(line + "\n")
        except Exception:
            pass


if __name__ == "__main__":
    print("OAuth Demo 服务启动: http://127.0.0.1:%d/" % PORT)
    HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
