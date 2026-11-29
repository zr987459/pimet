package com.xm486.pimet.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.xm486.pimet.PiMetConfig;
import com.xm486.pimet.ThemeManager;

import java.util.Locale;

/**
 * 工作台网页「布局缩放」（双指 + 悬浮球按钮共用同一个缩放值 web_zoom）。
 *
 * <p>与普通的放大镜式缩放不同，这里缩放的是页面的<b>布局尺寸</b>：
 * 通过改写本地页面的 viewport，令布局视口宽度 = 屏宽(CSS px) / 缩放比，页面缩放比固定为同一值。
 * 于是：</p>
 * <ul>
 *   <li>缩小（最低 25%）：页面按更宽的布局重新排版，整体变小、能看到更多内容，仍恰好铺满屏宽，两侧无空白；</li>
 *   <li>放大（最高 300%）：页面按更窄的布局重新排版，文字与控件变大并自动换行，永远不会横向溢出屏幕，无需左右拖动。</li>
 * </ul>
 * <p>原生放大镜式缩放在本地页面被禁用（min = max = 当前比例、user-scalable=no），
 * 双指手势由 {@link ScaleGestureDetector} 接管；单指滚动/点击照常交给网页（单指事件流从不消费）。
 * 缩放为 100% 时完全不改动页面。</p>
 * <p>媒体查询、vw/vh、fixed 定位都按新的布局视口计算，因此整页一致缩放。</p>
 * <p>仅作用于本地服务页面 (127.0.0.1 / localhost)，外部网站保持其原生行为。</p>
 */
public final class WebPinchZoom {

    public static final int MIN_ZOOM = 25;
    public static final int MAX_ZOOM = 300;

    /** 缩放值变化回调（双指过程中 committed=false，松手后 committed=true）。 */
    public interface Listener {
        void onZoomChanged(int percent, boolean committed);
    }

    /**
     * 自定义缩放值存取（Pi 浏览器用）：提供后<b>所有网页</b>都按布局缩放处理，值由调用方按网址分开保存；
     * get 返回 100 表示该页不改动（如桌面版网站）。不提供时只作用于本地页面、使用工作台共享值。
     */
    public interface Store {
        int get(String url);

        void set(String url, int pct);

        default boolean isDesktop(String url) {
            return false;
        }
    }

    /**
     * 注入脚本：只追加/更新<b>我们自己的</b> viewport meta（id=__pimet_vp，置于 head 末尾，后出现者生效），
     * 绝不删除或改写页面自带的 meta —— Pi-Web 基于 Next.js/React 19，head 里的 viewport meta 由 React 管理，
     * 外部删除后 React 在切换会话/路由时卸载它会抛错（parentNode 为 null），导致页面交互与滚动失效。
     * 页面原有的 viewport-fit / interactive-widget 等键原样保留；不再注入任何 CSS。
     * pct=100 时恢复为页面原始 viewport（若从未改动过则什么都不做）。
     */
    private static final String FIX_JS = "(function(){try{" +
            "if(!window.__pimetZoomFix){" +
            " window.__pimetZoomFix=function(force){" +
            "  var h=document.head; if(!h) return;" +
            "  var mine=document.getElementById('__pimet_vp');" +
            "  var ms=h.querySelectorAll('meta[name=\"viewport\"]');" +
            "  var orig=null;" +
            "  for(var i=0;i<ms.length;i++){ if(ms[i]!==mine) orig=ms[i]; }" +
            "  var oc=orig?(orig.getAttribute('content')||''):'width=device-width, initial-scale=1';" +
            "  var C=window.__pimetZoomVp;" +
            "  if(!C){ if(!mine) return; C=oc; }" +
            "  else { var keep=oc.split(',').map(function(x){return x.trim();}).filter(function(x){" +
            "    var k=x.split('=')[0].trim().toLowerCase();" +
            "    return k==='viewport-fit'||k==='interactive-widget'; });" +
            "    if(keep.length) C=C+','+keep.join(','); }" +
            "  if(!mine){ mine=document.createElement('meta'); mine.id='__pimet_vp'; mine.setAttribute('name','viewport'); }" +
            "  if(mine.getAttribute('content')!==C) mine.setAttribute('content',C);" +
            "  if(!mine.parentNode || ms[ms.length-1]!==mine || force){ if(mine.parentNode) mine.parentNode.removeChild(mine); h.appendChild(mine); }" +
            "  var st=document.getElementById('__pimet_zoom_css');" +
            "  var cs=window.__pimetZoomStyle;" +
            "  if(cs){" +
            "   if(!st){ st=document.createElement('style'); st.id='__pimet_zoom_css'; (h||document.documentElement).appendChild(st); }" +
            "   if(st.textContent!==cs) st.textContent=cs;" +
            "  }else if(st && st.parentNode){ st.parentNode.removeChild(st); }" +
            " };" +
            " if(window.MutationObserver && document.head){" +
            "  var n=0,t0=Date.now();" +
            "  new MutationObserver(function(list){" +
            "   var hit=false;" +
            "   for(var i=0;i<list.length;i++){ var m=list[i];" +
            "    if(m.type==='attributes'){ if(m.target.id!=='__pimet_vp' && m.target.getAttribute('name')==='viewport') hit=true; }" +
            "    else { for(var j=0;j<m.addedNodes.length;j++){ var a=m.addedNodes[j];" +
            "      if(a!==document.getElementById('__pimet_vp') && a.nodeName==='META' && a.getAttribute('name')==='viewport') hit=true; } }" +
            "   }" +
            "   if(!hit) return;" +
            "   var now=Date.now(); if(now-t0>1000){t0=now;n=0;} if(++n>20) return;" +
            "   window.__pimetZoomFix(true);" +
            "  }).observe(document.head,{childList:true,subtree:true,attributes:true,attributeFilter:['content']});" +
            " }" +
            "}" +
            "window.__pimetZoomFix();" +
            "}catch(e){}})();";

    private final WebView webView;
    private final Listener listener;
    private final Store store;
    private final ScaleGestureDetector detector;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private boolean pinching = false;
    private float liveZoom;          // 当前手势中的缩放（百分比，浮点）
    private int lastAppliedPct = -1;
    private long lastApplyAt = 0;
    private boolean applyPending = false;
    private TextView indicator;

    private final Runnable hideIndicator = new Runnable() {
        @Override
        public void run() {
            if (indicator != null) {
                indicator.animate().alpha(0f).setDuration(180).withEndAction(() -> {
                    if (indicator != null) indicator.setVisibility(View.GONE);
                }).start();
            }
        }
    };

    private final Runnable throttledApply = new Runnable() {
        @Override
        public void run() {
            applyPending = false;
            applyLive();
        }
    };

    private WebPinchZoom(WebView webView, Listener listener, Store store) {
        this.webView = webView;
        this.listener = listener;
        this.store = store;
        this.liveZoom = cur();
        this.detector = new ScaleGestureDetector(webView.getContext(),
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector d) {
                        if (!pinching) return true;
                        float f = d.getScaleFactor();
                        if (Float.isNaN(f) || f <= 0f) return true;
                        liveZoom = clampF(liveZoom * f);
                        scheduleApply();
                        return true;
                    }
                });
        this.detector.setQuickScaleEnabled(false);
    }

    /** 安装双指布局缩放手势（同时完成 WebSettings 配置）。 */
    public static WebPinchZoom attach(WebView webView, Listener listener) {
        return attach(webView, listener, null);
    }

    /** 带自定义存取的版本：所有网页都用布局缩放（Pi 浏览器）。 */
    public static WebPinchZoom attach(WebView webView, Listener listener, Store store) {
        if (webView == null) return null;
        configure(webView);
        WebPinchZoom z = new WebPinchZoom(webView, listener, store);
        webView.setOnTouchListener((v, e) -> z.onTouch(e));
        webView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            // 仅宽度变化（转屏/分屏）且非 100% 时重算；高度变化（键盘弹出）不触碰页面
            if ((r - l) != (or - ol) && (r - l) > 0 && z.handles(webView.getUrl()) && z.cur() != 100) {
                applyPct(webView, z.cur(), z.isDesktop(webView.getUrl()));
            }
        });
        return z;
    }

    private boolean handles(String url) {
        return store != null ? (url != null && !url.startsWith("about:")) : isLocal(url);
    }

    private int cur() {
        return store != null ? clamp(store.get(webView.getUrl())) : getZoom(webView.getContext());
    }

    private boolean isDesktop(String url) {
        return store != null && store.isDesktop(url);
    }

    /** 直接按百分比应用到当前页面（100 = 恢复页面原始 viewport）。 */
    public static void applyPercent(WebView webView, int pct) {
        applyPercent(webView, pct, false);
    }

    public static void applyPercent(WebView webView, int pct, boolean desktopMode) {
        if (webView != null) applyPct(webView, clamp(pct), desktopMode);
    }

    /**
     * WebSettings：外部网站仍可原生双指缩放；本地页面由 viewport 锁定比例、手势由本类接管。
     * 文字缩放固定 100%，避免与布局缩放叠加。
     */
    public static void configure(WebView webView) {
        if (webView == null) return;
        WebSettings ws = webView.getSettings();
        ws.setSupportZoom(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setTextZoom(100);
    }

    /** 读取共享缩放值（兼容旧版文字缩放值：直接沿用并夹在新范围内）。 */
    public static int getZoom(Context ctx) {
        return clamp(PiMetConfig.getWebZoom(ctx));
    }

    public static int clamp(int pct) {
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, pct));
    }

    private static float clampF(float pct) {
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, pct));
    }

    /** 保存并立即应用缩放值（悬浮球按钮调用）。 */
    public static int setZoom(WebView webView, int pct) {
        int z = clamp(pct);
        if (webView == null) return z;
        PiMetConfig.setWebZoom(webView.getContext(), z);
        webView.getSettings().setTextZoom(100);
        apply(webView, webView.getUrl());
        return z;
    }

    /** 页面可见/加载完成后调用：按保存的缩放值重设本地页面的布局视口。 */
    public static void apply(WebView webView, String url) {
        if (webView == null || !isLocal(url)) return;
        applyPct(webView, getZoom(webView.getContext()), false);
    }

    private static void applyPct(WebView webView, float pct, boolean desktopMode) {
        int rounded = Math.round(pct);
        if (rounded == 100) {
            try { webView.setInitialScale(0); } catch (Throwable ignored) {}
            // 100%：清理防溢出 CSS 与临时 viewport；若 reload 后 WebView 仍停留在旧比例（如 220%），则短暂锁到 1.0 再释放
            String js = "(function(){try{" +
                    "var d=document,h=d.head;" +
                    "var st=d.getElementById('__pimet_zoom_css');if(st&&st.parentNode)st.parentNode.removeChild(st);" +
                    "window.__pimetZoomVp=null;window.__pimetZoomStyle=null;" +
                    "var mine=d.getElementById('__pimet_vp');" +
                    "var isDesk=!!(window.__pimetVpCfg&&window.__pimetVpCfg.mode==='desktop')||" + (desktopMode ? "true" : "false") + ";" +
                    "if(isDesk){if(mine&&mine.parentNode)mine.parentNode.removeChild(mine);return;}" +
                    "var ms=h?h.querySelectorAll('meta[name=\"viewport\"]'):[];" +
                    "var orig=null;for(var i=0;i<ms.length;i++){if(ms[i]!==mine)orig=ms[i];}" +
                    "var oc=orig?(orig.getAttribute('content')||''):'';" +
                    "var vv=window.visualViewport;" +
                    "var stuck=!!(vv&&Math.abs(vv.scale-1)>0.06&&(mine||(orig&&/device-width/i.test(oc))));" +
                    "if(stuck&&h){" +
                    " var keep=oc.split(',').map(function(x){return x.trim();}).filter(function(x){" +
                    "  var k=x.split('=')[0].trim().toLowerCase();return k==='viewport-fit'||k==='interactive-widget';});" +
                    " var rst='width=device-width,initial-scale=1.0001,minimum-scale=1.0001,maximum-scale=1.0001';" +
                    " if(keep.length)rst+=','+keep.join(',');" +
                    " if(!mine){mine=d.createElement('meta');mine.id='__pimet_vp';mine.setAttribute('name','viewport');}" +
                    " mine.setAttribute('content',rst);" +
                    " if(mine.parentNode)mine.parentNode.removeChild(mine);" +
                    " h.appendChild(mine);" +
                    " void(d.documentElement&&d.documentElement.offsetWidth);" +
                    " setTimeout(function(){try{" +
                    "  if(window.__pimetZoomVp)return;" +
                    "  var m=d.getElementById('__pimet_vp');" +
                    "  if(m&&m.parentNode)m.parentNode.removeChild(m);" +
                    " }catch(e){}},60);" +
                    "}else if(mine&&mine.parentNode){" +
                    " mine.parentNode.removeChild(mine);" +
                    "}" +
                    "}catch(e){}})();";
            webView.evaluateJavascript(js, null);
            return;
        }
        float density = webView.getResources().getDisplayMetrics().density;
        int px = webView.getWidth();
        if (px <= 0) px = webView.getResources().getDisplayMetrics().widthPixels;
        float cssW = px / density;
        int layoutW = Math.max(1, Math.round(cssW * 100f / pct));
        // 实际页面比例按取整后的布局宽度反算，保证恰好铺满屏宽、不多出 1px 横向滚动
        float scale = cssW / layoutW;
        String s = String.format(Locale.US, "%.4f", scale);
        String vp = "width=" + layoutW + ",initial-scale=" + s + ",minimum-scale=" + s
                + ",maximum-scale=" + s + ",user-scalable=no";
        String overflowCss = desktopMode ? ""
                : (rounded > 100
                        ? "html,body{overflow-x:hidden!important;overflow-x:clip!important;max-width:100%!important;}img,video,svg,canvas{max-width:100%!important;}"
                        : "html,body{overflow-x:hidden!important;overflow-x:clip!important;max-width:100%!important;}");
        webView.evaluateJavascript("window.__pimetZoomVp=" + org.json.JSONObject.quote(vp)
                + ";window.__pimetZoomStyle=" + org.json.JSONObject.quote(overflowCss) + ";" + FIX_JS, null);
    }

    public static boolean isLocal(String url) {
        if (url == null) return false;
        return url.startsWith("http://127.0.0.1") || url.startsWith("http://localhost")
                || url.startsWith("https://127.0.0.1") || url.startsWith("https://localhost");
    }

    // ---------------- 手势 ----------------

    /**
     * 单指事件流一律原样交给 WebView（返回 false，绝不消费），网页及其内部滚动容器照常滑动。
     * 只有第二根手指按下时才接管：先给网页发一个与其已知状态一致的单指 ACTION_CANCEL，
     * 之后到全部手指抬起为止由缩放处理；下一次 ACTION_DOWN 总是重新交还网页。
     */
    private boolean onTouch(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            // 新手势开始：无论之前状态如何都复位，避免缩放状态残留吞掉后续滑动
            if (pinching) {
                pinching = false;
                commit();
            }
            if (handles(webView.getUrl())) detector.onTouchEvent(e);
            return false;
        }
        if (!pinching) {
            if (!handles(webView.getUrl())) return false;
            detector.onTouchEvent(e);
            if (a == MotionEvent.ACTION_POINTER_DOWN && e.getPointerCount() >= 2) {
                pinching = true;
                liveZoom = cur();
                lastAppliedPct = Math.round(liveZoom);
                // 取消网页里已开始的单指手势：只携带第一根手指，与网页已收到的事件流保持一致
                MotionEvent cancel = MotionEvent.obtain(e.getDownTime(), e.getEventTime(),
                        MotionEvent.ACTION_CANCEL, e.getX(0), e.getY(0), 0);
                webView.onTouchEvent(cancel);
                cancel.recycle();
                showIndicator(Math.round(liveZoom));
                return true;
            }
            return false;
        }
        detector.onTouchEvent(e);
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            pinching = false;
            commit();
        }
        return true;
    }

    private void scheduleApply() {
        int pct = Math.round(liveZoom);
        showIndicator(pct);
        if (listener != null) listener.onZoomChanged(pct, false);
        long now = System.currentTimeMillis();
        if (now - lastApplyAt >= 60) {
            handler.removeCallbacks(throttledApply);
            applyPending = false;
            applyLive();
        } else if (!applyPending) {
            applyPending = true;
            handler.postDelayed(throttledApply, 60 - (now - lastApplyAt));
        }
    }

    private void applyLive() {
        int pct = Math.round(liveZoom);
        lastApplyAt = System.currentTimeMillis();
        if (pct == lastAppliedPct) return;
        lastAppliedPct = pct;
        applyPct(webView, pct, isDesktop(webView.getUrl()));
    }

    private void commit() {
        handler.removeCallbacks(throttledApply);
        applyPending = false;
        int pct = Math.round(liveZoom);
        // 吸附到 5% 整数档；靠近 100% 时吸附回 100%
        if (Math.abs(pct - 100) <= 4) pct = 100;
        else pct = Math.round(pct / 5f) * 5;
        pct = clamp(pct);
        liveZoom = pct;
        if (store != null) store.set(webView.getUrl(), pct);
        else PiMetConfig.setWebZoom(webView.getContext(), pct);
        lastAppliedPct = pct;
        applyPct(webView, pct, isDesktop(webView.getUrl()));
        showIndicator(pct);
        if (listener != null) listener.onZoomChanged(pct, true);
        handler.removeCallbacks(hideIndicator);
        handler.postDelayed(hideIndicator, 700);
    }

    // ---------------- 百分比提示 ----------------

    private void showIndicator(int pct) {
        Context ctx = webView.getContext();
        // 悬浮/浏览器里的 WebView 用的是 ContextWrapper，向下找到真正承载它的 Activity
        Context base = ctx;
        while (!(base instanceof Activity) && base instanceof android.content.ContextWrapper
                && ((android.content.ContextWrapper) base).getBaseContext() != base) {
            base = ((android.content.ContextWrapper) base).getBaseContext();
        }
        if (indicator != null && (indicator.getContext() != base || !indicator.isAttachedToWindow())) {
            if (indicator.getParent() instanceof ViewGroup) ((ViewGroup) indicator.getParent()).removeView(indicator);
            indicator = null;
        }
        if (indicator == null) {
            if (!(base instanceof Activity)) return;
            ctx = base;
            View content = ((Activity) base).findViewById(android.R.id.content);
            if (!(content instanceof ViewGroup)) return;
            ThemeManager.ThemePalette palette = ThemeManager.getEffectivePalette(ctx);
            float d = ctx.getResources().getDisplayMetrics().density;
            indicator = new TextView(ctx);
            indicator.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            indicator.setTypeface(ThemeManager.MEDIUM_TYPEFACE);
            indicator.setTextColor(palette.text);
            indicator.setBackground(ThemeManager.createCardDrawable(ctx, palette, 10f));
            indicator.setPadding((int) (14 * d), (int) (6 * d), (int) (14 * d), (int) (6 * d));
            indicator.setSingleLine(true);
            indicator.setClickable(false);
            indicator.setFocusable(false);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            lp.topMargin = (int) (56 * d);
            ((ViewGroup) content).addView(indicator, lp);
        } else {
            ThemeManager.ThemePalette palette = ThemeManager.getEffectivePalette(ctx);
            indicator.setTextColor(palette.text);
            indicator.setBackground(ThemeManager.createCardDrawable(ctx, palette, 10f));
        }
        handler.removeCallbacks(hideIndicator);
        indicator.animate().cancel();
        indicator.setAlpha(1f);
        indicator.setVisibility(View.VISIBLE);
        indicator.bringToFront();
        indicator.setText(pct + "%");
    }
}
