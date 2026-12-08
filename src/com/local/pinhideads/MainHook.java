package com.local.pinhideads;

import android.app.Activity;
import android.content.res.Resources;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.webkit.WebView;
import android.widget.TextView;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static final String TARGET_PKG = "com.pinterest";
    private static final String TAG = "[PinHideAds] ";
    private static final int TAG_COLLAPSED = 0x7f0e2448;

    private static final Set<Activity> ATTACHED_ACTIVITIES =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> LOGGED_VIEWS =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<Class<?>> HOOKED_MEASURE_CLASSES =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<String> LOGGED_BLOCKED_HOSTS =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static final String[] BLOCKED_AD_DOMAIN_SUFFIXES = new String[] {
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "imasdk.googleapis.com",
            "amazon-adsystem.com",
            "an.facebook.com",
            "ads.facebook.com",
            "appsflyer.com",
            "appsflyersdk.com",
            "app-measurement.com"
    };

    // Sentinel for "no Pin model field found on this View class"
    private static final Field NO_PIN_FIELD;
    static {
        Field f = null;
        try {
            f = MainHook.class.getDeclaredField("TAG");
        } catch (Throwable ignored) {}
        NO_PIN_FIELD = f;
    }

    private static final Map<Class<?>, Field> PIN_MODEL_FIELD_CACHE = new ConcurrentHashMap<>();

    private static final class AdFieldSpec {
        final Field field;
        final String key;
        final boolean isBooleanFlag;
        AdFieldSpec(Field f, String k, boolean b) {
            this.field = f;
            this.key = k;
            this.isBooleanFlag = b;
        }
    }

    private static final Set<String> BOOL_AD_KEYS = new HashSet<>(Arrays.asList(
            "is_promoted",
            "is_third_party_ad",
            "is_active_ad",
            "is_cpc_ad",
            "is_downstream_promotion",
            "promoted_is_lead_ad",
            "promoted_is_max_video",
            "promoted_is_auto_assembled",
            "promoted_is_catalog_carousel_ad",
            "promoted_is_showcase",
            "promoted_is_quiz",
            "promoted_is_personalized",
            "has_active_boost_ads"
    ));

    private static final Set<String> NONNULL_AD_KEYS = new HashSet<>(Arrays.asList(
            "ad_data",
            "promoter",
            "third_party_ad",
            "boost_ads_data",
            "advertiser_id",
            "campaign_id_reformatted",
            "pin_promotion_id_reformatted",
            "ad_destination_url",
            "ad_targeting_attribution",
            "promoted_lead_form",
            "promoted_partnership_advertiser_name",
            "sponsorship"
    ));

    private static final Map<Class<?>, List<AdFieldSpec>> AD_FIELD_CACHE = new ConcurrentHashMap<>();

    private static int sIdNativeAdView = -1;
    private static int sIdAdChoice = -1;
    private static int sIdAdMedia = -1;
    private static int sIdAdInstallContainer = -1;
    private static int sIdAdPromotedLabel = -1;
    private static int sIdPinRep = -1;
    private static int sIdInterstitialContinue = -1;
    private static int sIdInterstitialBody = -1;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log(TAG + "v5 Loaded in " + lpparam.packageName + " (process=" + lpparam.processName + ")");

        hookAdNetworkBlocking();
        hookDataLayer(lpparam.classLoader);
        hookUiFallback(lpparam.classLoader);
    }

    // ==================== LAYER 0: IN-PROCESS 3P AD DOMAIN BLOCKING ====================

    private static boolean isBlockedAdHost(String host) {
        if (host == null || host.isEmpty()) return false;
        String h = host.toLowerCase(Locale.US);
        if (h.startsWith("adservice.google.")) {
            return true;
        }
        for (String suffix : BLOCKED_AD_DOMAIN_SUFFIXES) {
            if (h.equals(suffix) || h.endsWith("." + suffix)) {
                return true;
            }
        }
        return false;
    }

    private static String extractHost(String url) {
        if (url == null || url.isEmpty()) return null;
        try {
            return Uri.parse(url).getHost();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void logBlockedHostOnce(String via, String host) {
        String key = via + ":" + host.toLowerCase(Locale.US);
        if (LOGGED_BLOCKED_HOSTS.add(key)) {
            XposedBridge.log(TAG + "Blocked 3P ad host (" + via + "): " + host);
        }
    }

    private void hookAdNetworkBlocking() {
        // 0a. DNS resolution (covers OkHttp, HttpURLConnection, GMA Java HTTP, AppsFlyer, Firebase)
        try {
            XC_MethodHook dnsHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof String) {
                        String host = (String) param.args[0];
                        if (isBlockedAdHost(host)) {
                            logBlockedHostOnce("DNS", host);
                            param.setThrowable(new UnknownHostException("Blocked by PinHideAds: " + host));
                        }
                    }
                }
            };
            XposedHelpers.findAndHookMethod(InetAddress.class, "getAllByName", String.class, dnsHook);
            XposedHelpers.findAndHookMethod(InetAddress.class, "getByName", String.class, dnsHook);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        // 0b. URL.openConnection (catches cached DNS or direct HttpURLConnection ad requests)
        try {
            XC_MethodHook urlConnHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof URL) {
                        String host = ((URL) param.thisObject).getHost();
                        if (isBlockedAdHost(host)) {
                            logBlockedHostOnce("URL", host);
                            param.setThrowable(new IOException("Blocked by PinHideAds: " + host));
                        }
                    }
                }
            };
            XposedHelpers.findAndHookMethod(URL.class, "openConnection", urlConnHook);
            XposedHelpers.findAndHookMethod(URL.class, "openConnection", Proxy.class, urlConnHook);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        // 0c. WebView loads (catches GMA SDK Chromium WebView banners & interstitials)
        try {
            XC_MethodHook webViewUrlHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof String) {
                        String url = (String) param.args[0];
                        String host = extractHost(url);
                        if (isBlockedAdHost(host)) {
                            logBlockedHostOnce("WebView", host);
                            param.setResult(null);
                        }
                    }
                }
            };
            XposedHelpers.findAndHookMethod(WebView.class, "loadUrl", String.class, webViewUrlHook);
            XposedHelpers.findAndHookMethod(WebView.class, "loadUrl", String.class, Map.class, webViewUrlHook);
            XposedHelpers.findAndHookMethod(WebView.class, "loadDataWithBaseURL",
                    String.class, String.class, String.class, String.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            String baseUrl = (param.args != null && param.args.length > 0 && param.args[0] instanceof String)
                                    ? (String) param.args[0] : null;
                            String html = (param.args != null && param.args.length > 1 && param.args[1] instanceof String)
                                    ? (String) param.args[1] : null;
                            String host = extractHost(baseUrl);
                            if (isBlockedAdHost(host)) {
                                logBlockedHostOnce("WebViewBase", host);
                                param.setResult(null);
                            } else if (html != null && (html.contains("googlesyndication.com")
                                    || html.contains("doubleclick.net")
                                    || html.contains("googleadservices.com"))) {
                                logBlockedHostOnce("WebViewHTML", "google-ads-html");
                                param.setResult(null);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    // ==================== LAYER 1: DATA-LAYER FEED FILTERING ====================

    private void hookDataLayer(ClassLoader cl) {
        try {
            Class<?> pinDeser = XposedHelpers.findClassIfExists(
                    "com.pinterest.api.model.deserializer.PinDeserializer", cl);
            if (pinDeser != null) {
                XposedBridge.hookAllMethods(pinDeser, "c", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        filterResultList("PinDeserializer.c", param);
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        try {
            Class<?> mixedDeser = XposedHelpers.findClassIfExists(
                    "com.pinterest.api.model.deserializer.MixedModelDeserializer", cl);
            if (mixedDeser != null) {
                XposedBridge.hookAllMethods(mixedDeser, "e", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        filterResultList("MixedModelDeserializer.e", param);
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        try {
            Class<?> dynFeed = XposedHelpers.findClassIfExists(
                    "com.pinterest.legacy.feeds.DynamicFeed", cl);
            if (dynFeed != null) {
                XposedBridge.hookAllConstructors(dynFeed, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.args == null) return;
                        for (int i = 0; i < param.args.length; i++) {
                            if (param.args[i] instanceof List) {
                                List<?> orig = (List<?>) param.args[i];
                                int before = orig.size();
                                List<Object> filtered = filterToNewList(orig);
                                if (filtered.size() < before) {
                                    param.args[i] = filtered;
                                    XposedBridge.log(TAG + "DynamicFeed.<init> stripped "
                                            + (before - filtered.size()) + "/" + before + " ads");
                                }
                            }
                        }
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        try {
            Class<?> feedCls = XposedHelpers.findClassIfExists(
                    "com.pinterest.legacy.feeds.Feed", cl);
            if (feedCls != null) {
                for (Method m : feedCls.getDeclaredMethods()) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length == 1 && List.class.isAssignableFrom(pts[0])) {
                        XposedBridge.hookAllMethods(feedCls, m.getName(), new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                if (param.args != null && param.args.length == 1 && param.args[0] instanceof List) {
                                    List<?> orig = (List<?>) param.args[0];
                                    int before = orig.size();
                                    List<Object> filtered = filterToNewList(orig);
                                    if (filtered.size() < before) {
                                        param.args[0] = filtered;
                                        XposedBridge.log(TAG + "Feed." + m.getName() + " stripped "
                                                + (before - filtered.size()) + "/" + before + " ads");
                                    }
                                }
                            }
                        });
                    }
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private void filterResultList(String source, XC_MethodHook.MethodHookParam param) {
        Object res = param.getResult();
        if (!(res instanceof List)) return;
        List<?> list = (List<?>) res;
        int before = list.size();
        if (before == 0) return;

        int removed = 0;
        try {
            Iterator<?> it = list.iterator();
            while (it.hasNext()) {
                Object item = it.next();
                if (checkAdModel(item) != null) {
                    it.remove();
                    removed++;
                }
            }
        } catch (UnsupportedOperationException e) {
            List<Object> filtered = filterToNewList(list);
            removed = before - filtered.size();
            if (removed > 0) {
                param.setResult(filtered);
            }
        }
        if (removed > 0) {
            XposedBridge.log(TAG + source + " stripped " + removed + "/" + before + " ads");
        }
    }

    private List<Object> filterToNewList(List<?> orig) {
        ArrayList<Object> out = new ArrayList<>(orig.size());
        for (Object item : orig) {
            if (checkAdModel(item) == null) {
                out.add(item);
            }
        }
        return out;
    }

    private String checkAdModel(Object obj) {
        if (obj == null) return null;
        Class<?> cls = obj.getClass();
        String clsName = cls.getName();
        if (clsName.startsWith("java.") || clsName.startsWith("android.")) {
            return null;
        }
        List<AdFieldSpec> specs = getAdSpecs(cls);
        for (AdFieldSpec spec : specs) {
            try {
                Object val = spec.field.get(obj);
                if (val == null) continue;
                if (spec.isBooleanFlag) {
                    if (Boolean.TRUE.equals(val)) {
                        return spec.key;
                    }
                } else {
                    if (val instanceof CharSequence) {
                        if (((CharSequence) val).length() > 0) return spec.key;
                    } else if (val instanceof Collection) {
                        if (!((Collection<?>) val).isEmpty()) return spec.key;
                    } else {
                        return spec.key;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private List<AdFieldSpec> getAdSpecs(Class<?> cls) {
        List<AdFieldSpec> specs = AD_FIELD_CACHE.get(cls);
        if (specs != null) return specs;
        specs = inspectAdFields(cls);
        AD_FIELD_CACHE.put(cls, specs);
        return specs;
    }

    private List<AdFieldSpec> inspectAdFields(Class<?> cls) {
        List<AdFieldSpec> result = new ArrayList<>();
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            for (Field f : cur.getDeclaredFields()) {
                Annotation[] anns = f.getDeclaredAnnotations();
                if (anns == null || anns.length == 0) continue;
                for (Annotation a : anns) {
                    String s = a.toString();
                    for (String k : BOOL_AD_KEYS) {
                        if (s.contains("\"" + k + "\"") || s.contains("=" + k + ",") || s.contains("=" + k + ")")) {
                            f.setAccessible(true);
                            result.add(new AdFieldSpec(f, k, true));
                            break;
                        }
                    }
                    for (String k : NONNULL_AD_KEYS) {
                        if (s.contains("\"" + k + "\"") || s.contains("=" + k + ",") || s.contains("=" + k + ")")) {
                            f.setAccessible(true);
                            result.add(new AdFieldSpec(f, k, false));
                            break;
                        }
                    }
                }
            }
            cur = cur.getSuperclass();
        }
        return result.isEmpty() ? Collections.<AdFieldSpec>emptyList() : result;
    }

    private Object extractPinModelFromView(View pinRep) {
        if (pinRep == null) return null;
        Class<?> cls = pinRep.getClass();
        Field cached = PIN_MODEL_FIELD_CACHE.get(cls);
        if (cached == null) {
            cached = NO_PIN_FIELD;
            Class<?> cur = cls;
            outer:
            while (cur != null && !cur.getName().startsWith("android.")) {
                for (Field f : cur.getDeclaredFields()) {
                    Class<?> ft = f.getType();
                    if (ft.isPrimitive() || ft.isArray()) continue;
                    String fn = ft.getName();
                    if (fn.startsWith("java.") || fn.startsWith("android.") || fn.startsWith("androidx.") || fn.startsWith("kotlin.")) {
                        continue;
                    }
                    if (!getAdSpecs(ft).isEmpty()) {
                        f.setAccessible(true);
                        cached = f;
                        XposedBridge.log(TAG + "Discovered Pin model field: " + cur.getSimpleName() + "." + f.getName() + " (" + ft.getSimpleName() + ")");
                        break outer;
                    }
                }
                cur = cur.getSuperclass();
            }
            PIN_MODEL_FIELD_CACHE.put(cls, cached);
        }
        if (cached == NO_PIN_FIELD) return null;
        try {
            return cached.get(pinRep);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ==================== LAYER 2: UI FALLBACK + ZERO-GAP ONMEASURE ====================

    private void hookUiFallback(ClassLoader cl) {
        final Class<?> nativeAdViewCls = XposedHelpers.findClassIfExists(
                "com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdView", cl);
        final Class<?> bannerAdViewCls = XposedHelpers.findClassIfExists(
                "com.google.android.libraries.ads.mobile.sdk.banner.AdView", cl);
        final Class<?> iconAdViewCls = XposedHelpers.findClassIfExists(
                "com.google.android.libraries.ads.mobile.sdk.iconad.IconAdView", cl);
        final Class<?> carouselAdCls = XposedHelpers.findClassIfExists(
                "com.pinterest.feature.pincarouselads.view.SingleColumnCarouselPinView", cl);
        final Class<?> interstitialBodyCls = XposedHelpers.findClassIfExists(
                "com.pinterest.adsInterstitial.InterstitialOverlayBody", cl);

        try {
            XposedHelpers.findAndHookMethod(View.class, "onAttachedToWindow", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        View v = (View) param.thisObject;
                        // Full-screen Pinterest interstitial ad overlay
                        boolean isInterstitial = (interstitialBodyCls != null && interstitialBodyCls.isInstance(v))
                                || v.getClass().getName().equals("com.pinterest.adsInterstitial.InterstitialOverlayBody");
                        if (isInterstitial) {
                            dismissInterstitialOverlay(v);
                            return;
                        }

                        boolean isNativeAd = (nativeAdViewCls != null && nativeAdViewCls.isInstance(v))
                                || (bannerAdViewCls != null && bannerAdViewCls.isInstance(v))
                                || (iconAdViewCls != null && iconAdViewCls.isInstance(v));
                        boolean isCarouselAd = (carouselAdCls != null && carouselAdCls.isInstance(v))
                                || v.getClass().getName().startsWith("com.pinterest.feature.pincarouselads.view.SingleColumnCarousel");
                        if (isNativeAd || isCarouselAd) {
                            String reason = isNativeAd ? "gma_ad_attach" : "carousel_ad_attach";
                            collapseViewZeroMeasure(v, reason);
                            View rvItem = findRecyclerItemRoot(v);
                            if (rvItem != null && rvItem != v) {
                                collapseViewZeroMeasure(rvItem, reason + "_rv_item");
                            }
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }

        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = (Activity) param.thisObject;
                        String actName = activity.getClass().getName();
                        if (actName.endsWith(".AdActivity") || actName.contains("ads.mobile.sdk.common.AdActivity")) {
                            XposedBridge.log(TAG + "Finishing fullscreen AdActivity: " + actName);
                            activity.finish();
                            return;
                        }
                        initIds(activity.getResources());
                        if (ATTACHED_ACTIVITIES.add(activity)) {
                            attachObserver(activity);
                        }
                        scanActivity(activity);
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private void dismissInterstitialOverlay(final View bodyView) {
        if (!LOGGED_VIEWS.add(bodyView)) return;
        try {
            initIds(bodyView.getResources());
            // Find the overlay root (container holding both header+continue and body)
            View root = bodyView.getRootView();
            View overlayRoot = bodyView;
            ViewParent p = bodyView.getParent();
            for (int i = 0; i < 4 && p instanceof View; i++) {
                View pv = (View) p;
                overlayRoot = pv;
                if (sIdInterstitialContinue > 0 && pv.findViewById(sIdInterstitialContinue) != null) {
                    break;
                }
                p = pv.getParent();
            }
            overlayRoot.setAlpha(0f);

            final View searchScope = (sIdInterstitialContinue > 0 && overlayRoot.findViewById(sIdInterstitialContinue) != null)
                    ? overlayRoot : root;
            final Runnable clickContinue = new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!bodyView.isAttachedToWindow()) return;
                        if (sIdInterstitialContinue > 0 && searchScope != null) {
                            View btn = searchScope.findViewById(sIdInterstitialContinue);
                            if (btn != null) {
                                btn.setEnabled(true);
                                btn.setClickable(true);
                                btn.performClick();
                                XposedBridge.log(TAG + "Auto-dismissed interstitial ad overlay via Continue");
                            }
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                }
            };
            bodyView.post(clickContinue);
            bodyView.postDelayed(clickContinue, 150);
            bodyView.postDelayed(clickContinue, 400);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private void ensureZeroMeasureHooked(Class<?> viewCls) {
        if (viewCls == null || !View.class.isAssignableFrom(viewCls)) return;
        if (viewCls == View.class || viewCls == ViewGroup.class) return;
        if (!HOOKED_MEASURE_CLASSES.add(viewCls)) return;

        try {
            XposedHelpers.findAndHookMethod(viewCls, "onMeasure", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    View v = (View) param.thisObject;
                    if (Boolean.TRUE.equals(v.getTag(TAG_COLLAPSED))) {
                        try {
                            XposedHelpers.callMethod(v, "setMeasuredDimension", 0, 0);
                            param.setResult(null);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            XposedBridge.log(TAG + "Hooked zero-measure on " + viewCls.getName());
        } catch (Throwable ignored) {
            Class<?> sup = viewCls.getSuperclass();
            if (sup != null && !sup.getName().startsWith("android.")) {
                ensureZeroMeasureHooked(sup);
            }
        }
    }

    private void initIds(Resources res) {
        if (sIdNativeAdView != -1) return;
        sIdNativeAdView = res.getIdentifier("native_ad_view", "id", TARGET_PKG);
        sIdAdChoice = res.getIdentifier("ad_choice", "id", TARGET_PKG);
        sIdAdMedia = res.getIdentifier("ad_media", "id", TARGET_PKG);
        sIdAdInstallContainer = res.getIdentifier("ad_install_promoter_container", "id", TARGET_PKG);
        sIdAdPromotedLabel = res.getIdentifier("ad_promoted_label", "id", TARGET_PKG);
        sIdPinRep = res.getIdentifier("pin_rep_id", "id", TARGET_PKG);
        sIdInterstitialContinue = res.getIdentifier("interstitial_overlay_continue", "id", TARGET_PKG);
        sIdInterstitialBody = res.getIdentifier("interstitial_overlay_body", "id", TARGET_PKG);
    }

    private void attachObserver(final Activity activity) {
        View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
        if (decor == null) return;
        decor.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                try {
                    scanActivity(activity);
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
            }
        });
    }

    private void scanActivity(Activity activity) {
        View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
        if (decor instanceof ViewGroup) {
            if (sIdInterstitialBody > 0) {
                View interstitialBody = decor.findViewById(sIdInterstitialBody);
                if (interstitialBody != null && interstitialBody.isAttachedToWindow()) {
                    dismissInterstitialOverlay(interstitialBody);
                }
            }
            scanTreeForRecyclerViews((ViewGroup) decor);
        }
    }

    private void scanTreeForRecyclerViews(ViewGroup vg) {
        String clsName = vg.getClass().getName();
        if ("androidx.recyclerview.widget.RecyclerView".equals(clsName)) {
            scanRecyclerView(vg);
            return;
        }
        int count = vg.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = vg.getChildAt(i);
            if (child instanceof ViewGroup && child.getVisibility() != View.GONE) {
                scanTreeForRecyclerViews((ViewGroup) child);
            }
        }
    }

    private void scanRecyclerView(ViewGroup rv) {
        int count = rv.getChildCount();
        for (int i = 0; i < count; i++) {
            View item = rv.getChildAt(i);
            if (item == null || item.getClass().getName().contains("RecyclerView")) continue;

            String reason = matchAdItem(item);
            if (reason != null) {
                collapseViewZeroMeasure(item, reason);
            } else if (Boolean.TRUE.equals(item.getTag(TAG_COLLAPSED))) {
                restoreView(item);
            }
        }
    }

    private String matchAdItem(View item) {
        String clsName = item.getClass().getName();
        if (clsName.startsWith("com.pinterest.feature.pincarouselads.")) {
            return "carousel_ad_view";
        }
        if (sIdNativeAdView > 0 && item.findViewById(sIdNativeAdView) != null) {
            return "native_ad_view";
        }
        if (sIdAdChoice > 0 && item.findViewById(sIdAdChoice) != null) {
            return "ad_choice";
        }
        if (sIdAdMedia > 0 && item.findViewById(sIdAdMedia) != null) {
            return "ad_media";
        }
        if (sIdAdInstallContainer > 0 && item.findViewById(sIdAdInstallContainer) != null) {
            return "ad_install_container";
        }
        if (sIdAdPromotedLabel > 0) {
            View label = item.findViewById(sIdAdPromotedLabel);
            if (label instanceof TextView && label.getVisibility() == View.VISIBLE) {
                CharSequence t = ((TextView) label).getText();
                if (t != null && t.length() > 0) {
                    return "ad_promoted_label";
                }
            }
        }

        // Inspect underlying Pin model (ihw) attached to pin_rep_id (catches ALL 1P promoted/sponsored/video/shopping pins!)
        if (sIdPinRep > 0) {
            View pinRep = item.findViewById(sIdPinRep);
            if (pinRep != null) {
                Object pinModel = extractPinModelFromView(pinRep);
                String modelReason = checkAdModel(pinModel);
                if (modelReason != null) {
                    return "pin_model:" + modelReason;
                }
                CharSequence cd = pinRep.getContentDescription();
                if (cd != null) {
                    String lower = cd.toString().toLowerCase();
                    if (lower.contains("promoted by") || lower.contains("sponsored by")
                            || lower.contains("sponsored") || lower.startsWith("ad by ")
                            || lower.contains(", promoted")) {
                        return "promoted_pin_desc";
                    }
                }
            }
        }
        return null;
    }

    private View findRecyclerItemRoot(View v) {
        View cur = v;
        for (int depth = 0; depth < 6 && cur != null; depth++) {
            ViewParent parent = cur.getParent();
            if (parent == null) break;
            if ("androidx.recyclerview.widget.RecyclerView".equals(parent.getClass().getName())) {
                return cur;
            }
            if (parent instanceof View) {
                cur = (View) parent;
            } else {
                break;
            }
        }
        return null;
    }

    private void collapseViewZeroMeasure(View v, String reason) {
        ensureZeroMeasureHooked(v.getClass());
        boolean changed = false;
        v.setTag(TAG_COLLAPSED, Boolean.TRUE);
        if (v.getVisibility() != View.GONE) {
            v.setVisibility(View.GONE);
            changed = true;
        }
        v.setMinimumHeight(0);
        if (v.getPaddingTop() != 0 || v.getPaddingBottom() != 0) {
            v.setPadding(v.getPaddingLeft(), 0, v.getPaddingRight(), 0);
            changed = true;
        }
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null) {
            boolean lpChanged = false;
            if (lp.height != 0) {
                lp.height = 0;
                lpChanged = true;
            }
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                if (mlp.topMargin != 0 || mlp.bottomMargin != 0) {
                    mlp.topMargin = 0;
                    mlp.bottomMargin = 0;
                    lpChanged = true;
                }
            }
            if (lpChanged) {
                v.setLayoutParams(lp);
                changed = true;
            }
        }
        if (changed) {
            v.requestLayout();
            if (LOGGED_VIEWS.add(v)) {
                XposedBridge.log(TAG + "Collapsed (" + reason + "): " + v.getClass().getSimpleName());
            }
        }
    }

    private void restoreView(View v) {
        v.setTag(TAG_COLLAPSED, Boolean.FALSE);
        v.setVisibility(View.VISIBLE);
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && lp.height == 0) {
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            v.setLayoutParams(lp);
        }
        v.requestLayout();
    }
}
