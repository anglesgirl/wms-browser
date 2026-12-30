package com.anglesgirl.wmsbrowser

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.graphics.Color
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 扫码枪专用 WMS 浏览器（无地址栏、全屏）。
 * - 返回到顶级不退出 App
 * - 输入法只在手指点中输入框时弹，JS focus/扫码/方向键不弹
 * - 上下左右方向键空间导航（左右在文本中间先移光标）
 * - 扫码广播 + 文本（模拟键盘）双模式
 * - NO SESSION 立即回登录；保活 PING 可开关（菜单键）
 * - 闪退：渲染进程崩溃自动重建、未捕获异常落盘、广播注册兼容新系统
 */
class MainActivity : AppCompatActivity() {

    private var webView: NoImeWebView? = null
    private val targetUrl = "https://wms.pantum.com"
    private var scanReceiver: BroadcastReceiver? = null
    private val handler = Handler(Looper.getMainLooper())
    private var lastBackToast = 0L
    private var rendererGoneCount = 0

    // 文本模式（模拟键盘）扫码：字符先攒一小批再整串注入，避免逐字 evaluateJavascript
    private val textBuf = StringBuilder()
    private val flushTextRunnable = Runnable { flushTextBuffer(false) }

    // 页面当前焦点类型（JS focusin/轮询经 Bridge 上报）：
    // editable=可编辑输入框，activatable=按钮/链接/下拉/勾选等可激活元素，other=body/无焦点。
    // 非输入框状态下回车/空格/字符不能再无条件截获注入第一个输入框（v0.7.2 实测：
    // 焦点在按钮上按回车永远点不到按钮），要按焦点类型分发。
    @Volatile private var focusKind = "other"

    // 非输入框状态攒下的手动按键（原始 KeyEvent），flush 时判定：
    // 快速连发=扫码枪整串注入输入框；慢速=手动按键，原样重放给 WebView 走原生通道，
    // 这样按钮回车/空格激活、下拉选字、页面快捷键都是可信事件。
    private val pendingKeyEvents = mutableListOf<KeyEvent>()
    private var pendingFirstAt = 0L
    private var pendingLastAt = 0L
    private var pendingForceScan = false // ACTION_MULTIPLE 整串必是扫码枪

    // 按下已被我们截获的键，其抬起也要吞掉，避免 WebView 再处理一遍；
    // 按下放行原生通道的键，抬起必须同样放行（空格激活在抬起时触发）。
    private val swallowedUpCodes = mutableSetOf<Int>()

    private val prefs get() = getSharedPreferences("wms", Context.MODE_PRIVATE)
    private var keepAlive: Boolean
        get() = prefs.getBoolean("keepalive", true)
        set(v) = prefs.edit().putBoolean("keepalive", v).apply()

    private val scanActions = arrayOf(
        "android.intent.action.SCANRESULT",
        "nl.symbol.android.intent.action.SCANRESULT",
        "com.honeywell.decode.intent.action.SCAN_DECODING_RESULT",
        "android.intent.action.SCAN",
        "com.scanner.broadcast",
        "action.com.android.scanner",
        "android.intent.action.RECEIVE_SCANDATA_BROADCAST",
        "com.jb.action.GET_SCANDATA",
        "com.android.server.scannerservice.broadcast"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashLogger()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        )
        hideSystemUi()
        setupWebView()
        registerScanReceiver()
        webView?.loadUrl(targetUrl)
        showLastCrashIfAny()
    }

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemUi()
            // 原生焦点必须在 WebView 上，否则放行原生的回车/快捷键落空
            webView?.let { if (!it.hasFocus()) it.requestFocus() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun setupWebView() {
        val wv = NoImeWebView(this)
        webView = wv
        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.allowFileAccess = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.textZoom = 100
        s.setSupportZoom(true)
        s.cacheMode = WebSettings.LOAD_DEFAULT
        @Suppress("DEPRECATION")
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW)
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        wv.addJavascriptInterface(Bridge(), "WmsNative")

        wv.webChromeClient = object : WebChromeClient() {}
        wv.webViewClient = object : WebViewClient() {
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.proceed() // 内网自签
            }

            @Deprecated("deprecated")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                view.loadUrl(url); return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                focusKind = "other" // 新页面焦点未知，等注入的钩子回报当前焦点
                injectPageHooks()
                hideKeyboard()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    Toast.makeText(this@MainActivity, "加载失败，请检查内网后点菜单键刷新", Toast.LENGTH_LONG).show()
                }
            }

            @Deprecated("deprecated")
            override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) {
                // 子资源错误不弹，避免刷屏/误报
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // WebView 渲染进程崩溃（常见“奇怪闪退”）：不让整个 App 死，重建 WebView
                rendererGoneCount++
                logCrash("RenderProcessGone didCrash=${detail.didCrash()} count=$rendererGoneCount")
                handler.post {
                    try { (view.parent as? android.view.ViewGroup)?.removeView(view) } catch (_: Exception) {}
                    try { view.destroy() } catch (_: Exception) {}
                    if (webView === view) webView = null
                    setupWebView()
                    webView?.loadUrl(targetUrl)
                    Toast.makeText(this@MainActivity, "页面进程异常，已自动恢复，请重新登录", Toast.LENGTH_LONG).show()
                }
                return true
            }
        }
        // 顶部留白放原生层：整页（含绝对定位的灰色标题条）一起下移。
        // 不能给 body 加 padding-top——WMS 登录页标题背景是绝对定位的，
        // 文字被推下去、灰条留在原地，就会错位成一条奇怪的灰带（v0.7.1 实测）。
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.WHITE)
        val topInset = (14 * resources.displayMetrics.density).toInt()
        root.setPadding(0, topInset, 0, 0)
        root.addView(wv, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        wv.requestFocus()
    }

    inner class Bridge {
        /** 页面里手指点中输入框时调用：只放行这一次 IME。 */
        @JavascriptInterface
        fun allowIme() {
            runOnUiThread { webView?.allowImeOnce = true }
        }

        /** 页面焦点类型变化时上报，决定物理键盘按键怎么分发。 */
        @JavascriptInterface
        fun reportFocus(kind: String) {
            focusKind = kind
        }

        @JavascriptInterface
        fun sessionExpired() {
            runOnUiThread {
                Toast.makeText(this@MainActivity, "会话已过期，请重新登录", Toast.LENGTH_LONG).show()
                hideKeyboard()
            }
        }
    }

    private fun injectPageHooks() {
        val ka = if (keepAlive) "true" else "false"
        val js = """
        (function(){
          if (window.__wmsHooks) { window.__wmsKeepAlive=$ka; return; }
          window.__wmsHooks=true; window.__wmsKeepAlive=$ka;
          var m=document.querySelector('meta[name=viewport]');
          if(!m){m=document.createElement('meta');m.name='viewport';document.head.appendChild(m);}
          m.setAttribute('content','width=device-width, initial-scale=1.0, maximum-scale=3.0, user-scalable=yes');
          var st=document.createElement('style');
          // 焦点框不贴顶：只靠滚动偏移（老 WebView 不认 scroll-margin，
          // 靠下面 __wmsEnsureVisible 手动偏移兜底）。
          // 顶部留白在原生层做，页面里绝不加 body padding（会和绝对定位标题条错位）
          st.textContent=
            ':focus{outline:3px solid #ff9800 !important;outline-offset:1px;}'+
            'html{scroll-padding-top:56px !important;}'+
            'input,textarea,select,button,a[href],[tabindex]'+
            '{scroll-margin-top:56px !important;scroll-margin-bottom:64px !important;}';
          document.head.appendChild(st);

          // 把元素滚进可视区且距顶至少56px、距底至少64px，焦点框/光标不贴边
          window.__wmsEnsureVisible=function(el){
            try{
              el.scrollIntoView({block:'nearest',inline:'nearest'});
              var r=el.getBoundingClientRect();
              if(r.top<56) window.scrollBy(0,r.top-56);
              else if(r.bottom>innerHeight-64) window.scrollBy(0,r.bottom-(innerHeight-64));
            }catch(e){}
          };

          // 页面自动聚焦/点选时也保证焦点框不贴顶贴底
          document.addEventListener('focusin',function(e){
            var t=e.target;
            if(t&&(t.tagName==='INPUT'||t.tagName==='TEXTAREA'||t.tagName==='SELECT'||t.tagName==='BUTTON')){
              setTimeout(function(){window.__wmsEnsureVisible(t);},50);
            }
          },true);

          // 焦点类型上报：原生层据此分发物理键盘（输入框=注入文本，
          // 按钮/下拉等=原生通道激活，body=快捷键/扫码判定）
          var lastKind='';
          function kindOf(el){
            if(!el||el===document.body||el===document.documentElement) return 'other';
            if(el.isContentEditable) return 'editable';
            var tag=el.tagName;
            if(tag==='TEXTAREA') return (el.readOnly||el.disabled)?'other':'editable';
            if(tag==='INPUT'){
              var t=(el.type||'text').toLowerCase();
              if(t==='hidden') return 'other';
              if(['checkbox','radio','button','submit','reset','image','file','range','color']
                  .indexOf(t)>=0) return 'activatable';
              return (el.readOnly||el.disabled)?'other':'editable';
            }
            if(tag==='SELECT'||tag==='BUTTON') return 'activatable';
            if(tag==='A'&&el.href) return 'activatable';
            if(el.getAttribute&&(el.getAttribute('tabindex')!==null||
               el.getAttribute('role')==='button'||el.getAttribute('role')==='menuitem'))
              return 'activatable';
            return 'other';
          }
          function reportFocus(){
            var k=kindOf(document.activeElement);
            if(k!==lastKind){ lastKind=k; try{WmsNative.reportFocus(k);}catch(e){} }
          }
          document.addEventListener('focusin',reportFocus,true);
          document.addEventListener('focusout',function(){setTimeout(reportFocus,0);},true);
          setInterval(reportFocus,1000); // SPA 换屏/元素被删时兜底同步
          reportFocus();

          // 手指点中输入框才允许输入法；JS focus/扫码/方向键不走这里
          document.addEventListener('touchstart',function(e){
            var t=e.target;
            if(t&&(t.tagName==='INPUT'||t.tagName==='TEXTAREA'||t.tagName==='SELECT')&&!t.readOnly&&!t.disabled){
              try{WmsNative.allowIme();}catch(err){}
            }
          },true);

          function onWsMessage(data){
            try{
              if(typeof data==='string'&&data.indexOf('NO SESSION')>=0&&!window.__wmsNoSession){
                window.__wmsNoSession=true;
                try{WmsNative.sessionExpired();}catch(e){}
                setTimeout(function(){
                  try{ if(typeof exitScreen==='function'){exitScreen();return;} }catch(e){}
                  location.reload();
                },300);
              }
            }catch(e){}
          }
          function hookSocket(){
            try{
              if(window.ws&&ws.socket&&!ws.socket.__wmsHooked){
                ws.socket.__wmsHooked=true;
                ws.socket.addEventListener('message',function(ev){onWsMessage(ev.data);});
              }
            }catch(e){}
          }
          hookSocket(); setInterval(hookSocket,2000);

          // 保活：已登录且空闲时每90秒发协议PING（sendFinal proper queue）
          setInterval(function(){
            try{
              if(!window.__wmsKeepAlive) return;
              if(!window.ws||!ws.socket||ws.socket.readyState!==1||!ws.canSend) return;
              if(ws.sending||(ws.length&&ws.length>0)) return;
              if(!window.appConfig||!appConfig.st||appConfig.st==='1') return;
              if(window.currentScreen&&currentScreen.screenName==='L1') return;
              if(typeof generateID!=='function'||typeof ws.sendFinal!=='function') return;
              ws.sendFinal(generateID(),'PING','PING',function(){},null,false);
            }catch(e){}
          },90000);

          // 方向键空间导航
          window.__wmsDpad=function(dir){
            var els=[].slice.call(document.querySelectorAll(
              'input:not([type=hidden]),textarea,select,button,a[href],[tabindex]'));
            els=els.filter(function(el){
              if(el.disabled||el.offsetParent===null) return false;
              var r=el.getBoundingClientRect();
              return r.width>0&&r.height>0&&r.bottom>0&&r.right>0&&
                     r.top<innerHeight&&r.left<innerWidth;
            });
            if(!els.length) return 'none';
            var cur=document.activeElement;
            // 左右键在文本中间先移光标，到边才跳字段
            if((dir==='left'||dir==='right')&&cur&&(cur.tagName==='INPUT'||cur.tagName==='TEXTAREA')
               &&typeof cur.selectionStart==='number'){
              var v=cur.value||'';
              if(dir==='left'&&cur.selectionStart>0) return 'cursor';
              if(dir==='right'&&cur.selectionStart<v.length) return 'cursor';
            }
            if(!cur||els.indexOf(cur)<0){ els[0].focus(); scrollIt(els[0]); return 'first'; }
            var cr=cur.getBoundingClientRect(), cx=cr.left+cr.width/2, cy=cr.top+cr.height/2;
            var best=null,bestScore=1e18;
            els.forEach(function(el){
              if(el===cur) return;
              var r=el.getBoundingClientRect(), x=r.left+r.width/2, y=r.top+r.height/2;
              var dx=x-cx, dy=y-cy, primary, secondary;
              if(dir==='up'){ if(dy>=-4) return; primary=-dy; secondary=Math.abs(dx); }
              else if(dir==='down'){ if(dy<=4) return; primary=dy; secondary=Math.abs(dx); }
              else if(dir==='left'){ if(dx>=-4) return; primary=-dx; secondary=Math.abs(dy); }
              else { if(dx<=4) return; primary=dx; secondary=Math.abs(dy); }
              var score=primary+secondary*2.5;
              if(score<bestScore){bestScore=score;best=el;}
            });
            if(best){ best.focus(); scrollIt(best); return 'moved'; }
            return 'edge';
            function scrollIt(el){ if(window.__wmsEnsureVisible)__wmsEnsureVisible(el); }
          };
        })();
        """.trimIndent()
        try { webView?.evaluateJavascript(js, null) } catch (_: Exception) {}
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(window.decorView.windowToken, 0)
        } catch (_: Exception) {}
    }

    // ---- 返回：能退页退页，到顶级吞掉，绝不退出 ----
    @Deprecated("deprecated")
    override fun onBackPressed() {
        val wv = webView
        hideKeyboard()
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            val now = System.currentTimeMillis()
            if (now - lastBackToast > 3000) {
                lastBackToast = now
                Toast.makeText(this, "已在最顶级，返回不会退出", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 文本模式扫码枪可能整串发 ACTION_MULTIPLE（必是扫码，整串注入输入框）
        if (event.action == KeyEvent.ACTION_MULTIPLE) {
            val chars = event.characters
            if (!chars.isNullOrEmpty()) {
                bufferText(chars, null, forceScan = true)
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_UP) {
            // 按下被截获的键吞掉抬起；按下放行原生的键抬起也放行
            // （空格/回车激活按钮在抬起/按下时由 Chromium 处理，不能只给一半）
            if (swallowedUpCodes.remove(event.keyCode)) return true
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            // 回车/空格长按重复不重复激活/提交（方向键重复保留，方便连移焦点）
            if (event.repeatCount > 0 && (event.keyCode == KeyEvent.KEYCODE_ENTER ||
                    event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
                    event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                    event.keyCode == KeyEvent.KEYCODE_SPACE)
            ) {
                swallowUp(event)
                return true
            }
            val editable = focusKind == "editable"
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> { flushTextBuffer(false); swallowUp(event); return dpad("up") }
                KeyEvent.KEYCODE_DPAD_DOWN -> { flushTextBuffer(false); swallowUp(event); return dpad("down") }
                KeyEvent.KEYCODE_DPAD_LEFT -> { flushTextBuffer(false); swallowUp(event); return dpad("left") }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { flushTextBuffer(false); swallowUp(event); return dpad("right") }
                KeyEvent.KEYCODE_MENU -> { flushTextBuffer(false); swallowUp(event); showMenu(); return true }
                KeyEvent.KEYCODE_BACK -> { flushTextBuffer(false); swallowUp(event); onBackPressed(); return true }
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_DPAD_CENTER -> {
                    if (editable || textBuf.isNotEmpty()) {
                        // 输入框回车 / 扫码后缀回车：注入攒的字符后给输入框发 Enter。
                        // 非输入框但缓冲里有快速连发字符时 flush 内判定为扫码同样走这条。
                        flushTextBuffer(true)
                        swallowUp(event)
                        return true
                    }
                    // 非输入框（按钮/链接/下拉/body）：放行原生通道，
                    // Chromium 自己激活聚焦元素/派发页面回车处理，不再劫持到第一个输入框。
                    // 确认键（DPAD_CENTER）WebView 不一定认，映射成原生回车。
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                        val wv = webView
                        if (wv != null) {
                            if (!wv.hasFocus()) wv.requestFocus()
                            wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                            wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                        }
                        swallowUp(event)
                        return true
                    }
                    return passNative(event)
                }
                KeyEvent.KEYCODE_DEL -> {
                    if (textBuf.isNotEmpty()) {
                        textBuf.deleteCharAt(textBuf.length - 1)
                        if (pendingKeyEvents.isNotEmpty())
                            pendingKeyEvents.removeAt(pendingKeyEvents.size - 1)
                        scheduleFlush()
                        swallowUp(event)
                        return true
                    }
                    if (editable) {
                        deleteCharBeforeCursor()
                        swallowUp(event)
                        return true
                    }
                    return passNative(event) // 非输入框退格交给页面
                }
                KeyEvent.KEYCODE_TAB -> {
                    if (editable) {
                        flushTextBuffer(false)
                        swallowUp(event)
                        return dpad(if (event.isShiftPressed) "up" else "down")
                    }
                    return passNative(event) // 非输入框 Tab 按页面顺序移焦点（含 Shift+Tab）
                }
                else -> {
                    // 可打印字符（含空格）：先攒一小批，flush 时按焦点+速度判定去向。
                    // NoImeWebView 拦了 InputConnection，模拟键盘/扫码走系统通道
                    // 进不了输入框，必须在这里接；软键盘走 InputConnection 不经此路。
                    // Ctrl/Alt/Meta 组合是快捷键，直接放行原生。
                    if (!event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed) {
                        val uc = event.unicodeChar
                        if (uc != 0 && !Character.isISOControl(uc)) {
                            bufferText(uc.toChar().toString(), event, forceScan = false)
                            swallowUp(event)
                            return true
                        }
                    }
                    // Esc/F1-F12/PgUp/PgDn/Home/End/Insert/ForwardDel 等：
                    // 放行原生通道给页面（确保 WebView 有原生焦点，否则按键落空）
                    return passNative(event)
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun swallowUp(event: KeyEvent) {
        swallowedUpCodes.add(event.keyCode)
    }

    /** 放行原生通道：先保证 WebView 有原生焦点，再走默认分发（按下抬起成对）。 */
    private fun passNative(event: KeyEvent): Boolean {
        flushTextBuffer(false)
        val wv = webView
        if (wv != null && !wv.hasFocus()) wv.requestFocus()
        return super.dispatchKeyEvent(event)
    }

    private fun bufferText(s: String, event: KeyEvent?, forceScan: Boolean) {
        if (textBuf.isEmpty()) {
            pendingFirstAt = event?.eventTime ?: System.currentTimeMillis()
            pendingForceScan = false
        }
        pendingLastAt = event?.eventTime ?: System.currentTimeMillis()
        if (forceScan) pendingForceScan = true
        if (event != null) pendingKeyEvents.add(KeyEvent(event))
        textBuf.append(s)
        scheduleFlush()
    }

    private fun scheduleFlush() {
        handler.removeCallbacks(flushTextRunnable)
        // 扫码字符间隔极短，40ms 空闲即整串注入；手动打字延迟无感
        handler.postDelayed(flushTextRunnable, 40)
    }

    private fun jsEscape(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")
        .replace("\n", "\\n").replace("\r", "")

    /**
     * 处理攒下的按键，thenEnter 表示紧跟一个回车：
     * - 焦点在可编辑输入框，或快速连发（扫码枪，≥4 字符且平均间隔 ≤35ms，
     *   或 ACTION_MULTIPLE 整串）：整串注入输入框（无聚焦找第一个可见输入框），
     *   thenEnter 时给该输入框发 Enter 事件（扫码后缀/手动回车提交）。
     * - 非输入框慢速手动按键：原始 KeyEvent 原样重放给 WebView 走原生通道，
     *   空格激活按钮、下拉选字、菜单数字/字母快捷键都按页面原生行为走；
     *   thenEnter 时补发原生回车按下/抬起，激活聚焦元素。
     */
    private fun flushTextBuffer(thenEnter: Boolean) {
        handler.removeCallbacks(flushTextRunnable)
        val text = textBuf.toString()
        textBuf.setLength(0)
        val pending = pendingKeyEvents.toList()
        pendingKeyEvents.clear()
        val forceScan = pendingForceScan
        pendingForceScan = false
        if (text.isEmpty() && !thenEnter) return
        val scanBurst = forceScan ||
            (text.length >= 4 && pendingLastAt - pendingFirstAt <= text.length * 35L)
        if (focusKind != "editable" && !scanBurst) {
            val wv = webView ?: return
            if (!wv.hasFocus()) wv.requestFocus()
            for (ev in pending) {
                wv.dispatchKeyEvent(ev)
                wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, ev.keyCode))
            }
            if (thenEnter) {
                wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
            return
        }
        hideKeyboard()
        val esc = jsEscape(text)
        val enterJs = if (thenEnter) """
                      ['keydown','keypress','keyup'].forEach(function(type){
                        var ev;
                        try{ ev=new KeyboardEvent(type,{key:'Enter',code:'Enter',bubbles:true,cancelable:true}); }
                        catch(e){ ev=document.createEvent('Event'); ev.initEvent(type,true,true); }
                        try{Object.defineProperty(ev,'keyCode',{value:13});}catch(e){}
                        try{Object.defineProperty(ev,'which',{value:13});}catch(e){}
                        try{Object.defineProperty(ev,'charCode',{value:type==='keypress'?13:0});}catch(e){}
                        el.dispatchEvent(ev);
                      });
        """ else ""
        try {
            webView?.evaluateJavascript(
                """
                (function(){
                  var el=document.activeElement;
                  if(!el||(el.tagName!=='INPUT'&&el.tagName!=='TEXTAREA')){
                    var els=document.querySelectorAll('input,textarea');
                    for(var i=0;i<els.length;i++){
                      var t=(els[i].type||'').toLowerCase();
                      if(els[i].offsetParent!==null&&!els[i].disabled&&
                         t!=='hidden'&&t!=='checkbox'&&t!=='radio'&&t!=='button'&&t!=='submit'){
                        el=els[i];break;
                      }
                    }
                    if(el) el.focus();
                  }
                  if(!el) return 'no-input';
                  var text='$esc';
                  if(text){
                    var s=el.selectionStart, e=el.selectionEnd;
                    if(typeof s==='number'&&s!==null&&typeof e==='number'){
                      el.value=el.value.slice(0,s)+text+el.value.slice(e);
                      try{el.setSelectionRange(s+text.length,s+text.length);}catch(err){}
                    } else {
                      el.value=(el.value||'')+text;
                    }
                    try{el.dispatchEvent(new Event('input',{bubbles:true}));}catch(err){}
                    try{if(window.__wmsEnsureVisible)__wmsEnsureVisible(el);}catch(err){}
                  }
                  $enterJs
                  return 'ok';
                })();
                """.trimIndent(), null
            )
        } catch (_: Exception) {}
    }

    private fun deleteCharBeforeCursor() {
        try {
            webView?.evaluateJavascript(
                """
                (function(){
                  var el=document.activeElement;
                  if(!el||(el.tagName!=='INPUT'&&el.tagName!=='TEXTAREA')) return;
                  var s=el.selectionStart, e=el.selectionEnd;
                  if(typeof s==='number'&&s!==null&&typeof e==='number'){
                    if(s!==e){ el.value=el.value.slice(0,s)+el.value.slice(e); }
                    else if(s>0){ el.value=el.value.slice(0,s-1)+el.value.slice(s); s=s-1; }
                    try{el.setSelectionRange(s,s);}catch(err){}
                  } else if(el.value){
                    el.value=el.value.slice(0,-1);
                  }
                  try{el.dispatchEvent(new Event('input',{bubbles:true}));}catch(err){}
                })();
                """.trimIndent(), null
            )
        } catch (_: Exception) {}
    }

    private fun dpad(dir: String): Boolean {
        val wv = webView ?: return true
        // 先问页面：cursor=让系统移光标，其余我们已处理
        wv.evaluateJavascript(
            "(window.__wmsDpad?window.__wmsDpad('$dir'):'none')"
        ) { result ->
            if (result != null && result.contains("cursor")) {
                // 补发一个方向键给输入框移光标（避免递归走 dispatch）
                val code = if (dir == "left") KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
                wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            }
        }
        return true
    }

    private fun showMenu() {
        val items = arrayOf(
            "刷新页面",
            if (keepAlive) "保活：开（点此关）" else "保活：关（点此开）",
            "扫码模式说明（广播/文本）",
            "查看闪退日志",
            "清除闪退日志"
        )
        AlertDialog.Builder(this)
            .setTitle("WMS 浏览器")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> webView?.reload()
                    1 -> {
                        keepAlive = !keepAlive
                        injectPageHooks()
                        Toast.makeText(this, if (keepAlive) "保活已开" else "保活已关", Toast.LENGTH_SHORT).show()
                    }
                    2 -> AlertDialog.Builder(this).setTitle("扫码模式")
                        .setMessage("广播模式和文本模式（模拟键盘）都支持，扫码枪里设哪种都行。\n\n文本模式：扫码字符直接进当前聚焦的输入框，后缀回车会触发页面回车。没聚焦时自动进第一个可见输入框。\n\n非输入框状态：方向键移焦点，回车/空格激活聚焦的按钮，数字/字母等按键按页面快捷键走。")
                        .setPositiveButton("知道了", null).show()
                    3 -> showCrashLog()
                    4 -> { crashFile().delete(); Toast.makeText(this, "已清除", Toast.LENGTH_SHORT).show() }
                }
            }.show()
    }

    // ---- 扫码广播 ----
    private fun registerScanReceiver() {
        try {
            val filter = IntentFilter()
            for (a in scanActions) filter.addAction(a)
            scanReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent == null) return
                    val barcode = extractBarcode(intent) ?: return
                    if (barcode.isNotEmpty()) injectBarcode(barcode)
                }
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(scanReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(scanReceiver, filter)
            }
        } catch (e: Exception) {
            logCrash("registerReceiver: ${e.message}")
        }
    }

    private fun extractBarcode(intent: Intent): String? {
        val keys = arrayOf(
            "android.intent.extra.SCAN_BROADCAST_DATA",
            "data", "scannerdata",
            "SCAN_RESULT", "scan_result", "barcode", "Barcode", "text",
            "decoded_data", "SCAN_BARCODE1", "BARCODE", "value", "scanData", "code"
        )
        val ex = intent.extras ?: return null
        for (k in keys) {
            if (ex.containsKey(k)) {
                val v = try { ex.getString(k) } catch (_: Exception) { null }
                if (!v.isNullOrBlank()) return v.trim()
            }
        }
        return null
    }

    private fun injectBarcode(barcode: String) {
        runOnUiThread {
            hideKeyboard()
            val esc = jsEscape(barcode)
            try {
                webView?.evaluateJavascript(
                    """
                    (function(){
                      var el=document.activeElement;
                      if(!el||(el.tagName!=='INPUT'&&el.tagName!=='TEXTAREA')){
                        var els=document.querySelectorAll('input,textarea');
                        for(var i=0;i<els.length;i++){ if(els[i].offsetParent!==null){el=els[i];break;} }
                      }
                      if(!el) return 'no-input';
                      el.focus(); el.value='$esc';
                      try{el.dispatchEvent(new Event('input',{bubbles:true}));}catch(e){}
                      try{el.dispatchEvent(new Event('change',{bubbles:true}));}catch(e){}
                      try{if(window.__wmsEnsureVisible)__wmsEnsureVisible(el);}catch(e){}
                      return 'ok';
                    })();
                    """.trimIndent(), null
                )
            } catch (_: Exception) {}
        }
    }

    // ---- 闪退日志 ----
    private fun crashFile() = File(filesDir, "crash.log")

    private fun logCrash(msg: String) {
        try {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            crashFile().appendText("[$ts] $msg\n")
            // 只留最近约 64KB
            val f = crashFile()
            if (f.length() > 65536) f.writeText(f.readText().takeLast(32768))
        } catch (_: Exception) {}
    }

    private fun installCrashLogger() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
                logCrash("Uncaught ${thread.name}: $sw")
            } catch (_: Exception) {}
            prev?.uncaughtException(thread, e)
        }
    }

    private fun showLastCrashIfAny() {
        try {
            val f = crashFile()
            if (f.exists() && f.length() > 0 && !prefs.getBoolean("crash_seen", false)) {
                prefs.edit().putBoolean("crash_seen", true).apply()
                Toast.makeText(this, "上次有闪退记录，菜单键可查看日志", Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {}
    }

    private fun showCrashLog() {
        val text = try {
            val f = crashFile()
            if (f.exists()) f.readText().takeLast(6000) else "无记录"
        } catch (_: Exception) { "读取失败" }
        AlertDialog.Builder(this).setTitle("闪退日志").setMessage(text)
            .setPositiveButton("关闭", null).show()
    }

    override fun onResume() {
        super.onResume()
        try { webView?.onResume() } catch (_: Exception) {}
        hideSystemUi()
    }

    override fun onPause() {
        try { webView?.onPause() } catch (_: Exception) {}
        super.onPause()
    }

    override fun onDestroy() {
        try { scanReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        scanReceiver = null
        try {
            webView?.let { wv ->
                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                wv.destroy()
            }
        } catch (_: Exception) {}
        webView = null
        super.onDestroy()
    }
}

/**
 * 输入法门控：默认不给 InputConnection（不弹）。
 * 只有页面 touchstart 点中输入框经 Bridge 置 allowImeOnce 后放行一次；
 * JS focus、扫码注入、方向键导航都不会弹。
 */
class NoImeWebView(context: Context) : WebView(context) {
    @Volatile var allowImeOnce = false

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (allowImeOnce) {
            allowImeOnce = false
            return super.onCreateInputConnection(outAttrs)
        }
        return null
    }
}
