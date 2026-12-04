package com.landosol.toolbox.protocol.bilibili

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object GeetestPageBuilder {
    fun build(challenge: CaptchaChallenge): String {
        val gt = javascriptString(challenge.gt)
        val challengeValue = javascriptString(challenge.challenge)
        return """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1" />
              <style>
                body { font-family: sans-serif; padding: 20px; background: #fff; color: #222; }
                #status { margin-bottom: 16px; }
                #captcha { min-height: 120px; }
              </style>
              <script src="https://static.geetest.com/static/tools/gt.js" onerror="window.__gtLoadFailed=true;"></script>
            </head>
            <body>
              <div id="status">正在加载官方验证组件…</div>
              <div id="captcha"></div>
              <script>
                (function () {
                  function setStatus(text) {
                    var el = document.getElementById("status");
                    if (el) el.textContent = text;
                  }
                  if (window.__gtLoadFailed || typeof initGeetest !== "function") {
                    setStatus("验证组件脚本加载失败，请检查网络或代理后重试");
                    if (window.AndroidCaptcha && typeof window.AndroidCaptcha.onError === "function") {
                      window.AndroidCaptcha.onError("验证组件脚本加载失败");
                    }
                    return;
                  }
                  initGeetest({
                    gt: $gt,
                    challenge: $challengeValue,
                    offline: false,
                    new_captcha: true,
                    product: "float",
                    width: "100%"
                  }, function (captcha) {
                    captcha.appendTo("#captcha");
                    captcha.onReady(function () {
                      setStatus("请手动完成验证");
                    });
                    captcha.onSuccess(function () {
                      var result = captcha.getValidate();
                      if (result && result.geetest_validate) {
                        var payload = JSON.stringify({
                          geetest_challenge: result.geetest_challenge || "",
                          geetest_validate: result.geetest_validate,
                          geetest_seccode: result.geetest_seccode || ""
                        });
                        setStatus("验证已完成，正在回传给助手…");
                        AndroidCaptcha.onSolved(payload);
                      } else {
                        setStatus("验证结果为空，请重试");
                        AndroidCaptcha.onError("验证结果为空");
                      }
                    });
                    captcha.onError(function () {
                      setStatus("验证组件加载失败，请重试");
                      AndroidCaptcha.onError("验证组件加载失败");
                    });
                  });
                })();
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun javascriptString(value: String): String = Json.encodeToString(value)
        .replace("<", "\\u003c")
        .replace(">", "\\u003e")
        .replace("&", "\\u0026")
}
