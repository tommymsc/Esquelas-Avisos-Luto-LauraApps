package com.lauraapps.esquelas;

import android.app.Activity;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import com.google.android.gms.ads.appopen.AppOpenAd;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.google.android.gms.ads.AdListener;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.AdSize;
import com.google.android.gms.ads.AdView;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.MobileAds;
import com.google.android.gms.ads.AdError;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.gms.ads.interstitial.InterstitialAd;
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.UserMessagingPlatform;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ads are completely isolated from the memorial renderer and photo storage.
 * Debug builds use Google's sample IDs; release builds require this app's own IDs.
 * Consent is refreshed before requests. Ads never block editing, saving or sharing.
 */
final class AdsController {
    private final Activity activity;
    private final Runnable privacyUiChanged;
    private ConsentInformation consent;
    private FrameLayout bannerContainer;
    private AdView banner;
    private InterstitialAd interstitial;
    private final AtomicBoolean initializing = new AtomicBoolean(false);
    private boolean ready = false, destroyed = false, interstitialLoading = false;
    private boolean foreground = false, bannerLoaded = false;
    private boolean consentPending=true, sdkInitialized=false, fullscreen=false;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private boolean openingPending=false, openingLoading=false, openingShowing=false;
    private long openingDeadline, openingEarliest, openingRetryAt;
    private AppOpenAd openingAd;
    private Runnable openingFinished;
    private final Runnable openingTick=this::evaluateOpening;
    private final Runnable retryInterstitial=this::loadInterstitial;
    private long interstitialRetryAt;
    void beginOpening(Runnable done){
        openingPending=true;openingFinished=done;
        long now=SystemClock.elapsedRealtime();openingDeadline=now+22000L;openingEarliest=now+800L;
        handler.post(openingTick);
    }
    private boolean allowed(){return ready&&sdkInitialized&&!destroyed&&!consentPending&&consent!=null&&consent.canRequestAds()&&!activity.isFinishing()&&!activity.isDestroyed();}
    private void evaluateOpening(){
        handler.removeCallbacks(openingTick);
        if(destroyed||!openingPending||openingShowing)return;
        long now=SystemClock.elapsedRealtime();
        if(now>=openingDeadline){finishOpening();return;}
        if(allowed()&&foreground&&!fullscreen){
            if(openingAd!=null&&now>=openingEarliest&&activity.hasWindowFocus()){showOpening();return;}
            if(openingAd==null&&!openingLoading&&now>=openingRetryAt){
                openingLoading=true;
                try{AppOpenAd.load(activity,BuildConfig.APP_OPEN_AD_UNIT,new AdRequest.Builder().build(),new AppOpenAd.AppOpenAdLoadCallback(){
                    @Override public void onAdLoaded(AppOpenAd ad){openingLoading=false;if(!openingPending||destroyed||SystemClock.elapsedRealtime()>=openingDeadline||!allowed())return;openingAd=ad;evaluateOpening();}
                    @Override public void onAdFailedToLoad(LoadAdError e){openingLoading=false;openingRetryAt=SystemClock.elapsedRealtime()+2500L;android.util.Log.w("EsquelasAds","App Open load: "+e);}
                });}catch(RuntimeException e){openingLoading=false;openingRetryAt=SystemClock.elapsedRealtime()+2500L;}
            }
        }
        handler.postDelayed(openingTick,Math.min(500L,Math.max(1L,openingDeadline-now)));
    }
    private void showOpening(){
        if(!allowed()||!foreground||!activity.hasWindowFocus()||fullscreen||openingAd==null||SystemClock.elapsedRealtime()>=openingDeadline)return;
        AppOpenAd ad=openingAd;openingAd=null;openingShowing=true;fullscreen=true;
        ad.setFullScreenContentCallback(new FullScreenContentCallback(){
            @Override public void onAdShowedFullScreenContent(){lastInterstitialAt=SystemClock.elapsedRealtime();}
            @Override public void onAdImpression(){android.util.Log.d("EsquelasAds","App Open impression");}
            @Override public void onAdDismissedFullScreenContent(){fullscreen=false;finishOpening();}
            @Override public void onAdFailedToShowFullScreenContent(AdError e){fullscreen=false;android.util.Log.w("EsquelasAds","App Open show: "+e);finishOpening();}
        });
        try{ad.show(activity);}catch(RuntimeException e){fullscreen=false;finishOpening();}
    }
    private void finishOpening(){
        if(!openingPending)return;openingPending=false;openingAd=null;handler.removeCallbacks(openingTick);
        Runnable done=openingFinished;openingFinished=null;
        if(!destroyed&&!activity.isFinishing()&&!activity.isDestroyed()){if(done!=null)done.run();createBannerIfAppropriate();loadInterstitial();}
    }
    private int bannerWidthDp = 0;
    private long interstitialLoadedAt = 0L;
    private final long startedAt = SystemClock.elapsedRealtime();
    private long lastInterstitialAt = 0L;
    private int completedExports = 0;
    // One completed design is enough; never interrupt saving/sharing or app launch.
    private static final long FIRST_AD_GRACE_MS = 0L;
    private static final long INTERSTITIAL_COOLDOWN_MS = 60_000L;

    AdsController(Activity activity, Runnable privacyUiChanged) {
        this.activity = activity;
        this.privacyUiChanged = privacyUiChanged;
    }

    private boolean validConfiguration() {
        boolean bannerValid = BuildConfig.BANNER_AD_UNIT.matches("ca-app-pub-[0-9]{16}/[0-9]{10}");
        boolean fullValid = BuildConfig.INTERSTITIAL_AD_UNIT.matches("ca-app-pub-[0-9]{16}/[0-9]{10}");
        return bannerValid || fullValid;
    }

    void start() {
        if (!validConfiguration()) return;
        consent = UserMessagingPlatform.getConsentInformation(activity);
        ConsentRequestParameters params = new ConsentRequestParameters.Builder().build();
        consent.requestConsentInfoUpdate(activity, params, () -> {
            if (destroyed) return;
            privacyUiChanged.run();
            UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity, formError -> {
                consentPending=false;
                if (!destroyed) initializeIfAllowed();
                createBannerIfAppropriate();loadInterstitial();
            });
            // Cached consent from a previous launch may already allow loading.
            initializeIfAllowed();
        }, error -> {
            consentPending=false;
            if (!destroyed) initializeIfAllowed(); // UMP may allow previous consent.
        });
    }

    boolean privacyOptionsRequired() {
        return consent != null &&
            consent.getPrivacyOptionsRequirementStatus() ==
                ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
    }

    void showPrivacyOptions() {
        if (consent == null || !privacyOptionsRequired()) return;
        consentPending=true;interstitial=null;openingAd=null;destroyBanner();
        UserMessagingPlatform.showPrivacyOptionsForm(activity, formError -> {
            consentPending=false;
            if (destroyed) return;
            // Never load new ads when UMP no longer allows requests.
            if (!consent.canRequestAds()) {
                ready = false;
                destroyBanner();
                interstitial = null;
            } else { if (sdkInitialized) { ready = true; createBannerIfAppropriate();loadInterstitial(); } else initializeIfAllowed(); }
            privacyUiChanged.run();
        });
    }

    private void initializeIfAllowed() {
        if (destroyed || consent == null || !consent.canRequestAds() ||
            !initializing.compareAndSet(false,true)) return;
        new Thread(() -> {
            try {
                MobileAds.initialize(activity, status -> activity.runOnUiThread(() -> {
                    if (destroyed) return;
                    sdkInitialized=true;ready = true;
                    createBannerIfAppropriate();
                    loadInterstitial();
                }));
            } catch (RuntimeException ignored) {
                initializing.set(false); // App still works completely without ads.
            }
        }, "admob-init").start();
    }

    void attachBanner(FrameLayout container) {
        if (bannerContainer != container) detachBanner();
        bannerContainer = container;
        if (container == null) return;
        container.setVisibility(View.VISIBLE);
        container.post(() -> {
            if (bannerContainer == container) createBannerIfAppropriate();
        });
    }

    private void createBannerIfAppropriate() {
        if (!allowed() || openingPending || fullscreen || !foreground || bannerContainer == null ||
            consent == null || !consent.canRequestAds() || BuildConfig.BANNER_AD_UNIT.isEmpty()) return;
        FrameLayout target = bannerContainer;
        int widthDp = (int)(target.getWidth() / activity.getResources().getDisplayMetrics().density);
        if (widthDp <= 0) {
            target.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override public void onLayoutChange(View v,int l,int t,int r,int b,int ol,int ot,int or,int ob) {
                    if (r <= l) return;
                    v.removeOnLayoutChangeListener(this);
                    if (bannerContainer == target) createBannerIfAppropriate();
                }
            });
            return;
        }
        if (banner != null && bannerWidthDp != widthDp) destroyBanner();
        if (banner != null) {
            if (banner.getParent() instanceof ViewGroup && banner.getParent() != target)
                ((ViewGroup)banner.getParent()).removeView(banner);
            if (banner.getParent() == null) target.addView(banner, bannerParams());
            banner.resume();
            target.setVisibility(View.VISIBLE);
            return;
        }
        try {
            AdView ad = new AdView(activity);
            ad.setAdUnitId(BuildConfig.BANNER_AD_UNIT);
            ad.setAdSize(AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(activity, widthDp));
            banner = ad;
            bannerWidthDp = widthDp;
            target.addView(ad, bannerParams());
            ad.setAdListener(new AdListener() {
                @Override public void onAdLoaded() {
                    if (destroyed || banner != ad) return;
                    bannerLoaded = true;
                    android.util.Log.d("EsquelasAds", "Banner loaded");
                }
                @Override public void onAdImpression() {
                    android.util.Log.d("EsquelasAds", "Banner impression");
                }
                @Override public void onAdFailedToLoad(LoadAdError error) {
                    if (destroyed || banner != ad) return;
                    android.util.Log.w("EsquelasAds", "Banner load failed: " + error);
                    // Let AdMob's configured automatic refresh handle subsequent requests.
                }
            });
            ad.loadAd(new AdRequest.Builder().build());
        } catch (RuntimeException ignored) {
            destroyBanner();
        }
    }

    private FrameLayout.LayoutParams bannerParams() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER);
    }

    void detachBanner() {
        bannerContainer = null;
        if (banner == null) return;
        banner.pause();
        if (banner.getParent() instanceof ViewGroup)
            ((ViewGroup)banner.getParent()).removeView(banner);
    }

    void pause() {
        foreground = false;
        if (banner != null) banner.pause();
    }

    void resume() {
        foreground = true;
        createBannerIfAppropriate();loadInterstitial();if(openingPending)evaluateOpening();
    }

    private void destroyBanner() {
        if (banner == null) return;
        AdView old = banner;
        banner = null;
        bannerLoaded = false;
        bannerWidthDp = 0;
        if (old.getParent() instanceof ViewGroup)
            ((ViewGroup)old.getParent()).removeView(old);
        old.destroy();
    }

    private void loadInterstitial() {
        if (!allowed() || openingPending || fullscreen || !foreground || SystemClock.elapsedRealtime()<interstitialRetryAt ||
            BuildConfig.INTERSTITIAL_AD_UNIT.isEmpty() ||
            interstitialLoading || interstitial != null) return;
        interstitialLoading = true;
        try { InterstitialAd.load(activity, BuildConfig.INTERSTITIAL_AD_UNIT,
            new AdRequest.Builder().build(), new InterstitialAdLoadCallback() {
                @Override public void onAdLoaded(InterstitialAd loaded) {
                    interstitialLoading = false;
                    if (!destroyed && consent.canRequestAds()) { interstitial = loaded; interstitialLoadedAt = SystemClock.elapsedRealtime(); }
                }
                @Override public void onAdFailedToLoad(LoadAdError error) {
                    interstitialLoading = false;
                    interstitial = null;
                    android.util.Log.w("EsquelasAds", "Interstitial load failed: "+error);
                    interstitialRetryAt=SystemClock.elapsedRealtime()+30000L;
                    handler.removeCallbacks(retryInterstitial);handler.postDelayed(retryInterstitial,30000L);
                }
            }); } catch(RuntimeException e){interstitialLoading=false;interstitialRetryAt=SystemClock.elapsedRealtime()+30000L;handler.postDelayed(retryInterstitial,30000L);}
    }

    /** Count a successful save or share, never a failed export or a mere button tap. */
    void completedImageExport() {
        completedExports = Math.min(1, completedExports + 1);
        if (interstitial != null && SystemClock.elapsedRealtime()-interstitialLoadedAt >= 3_300_000L) interstitial = null;
        loadInterstitial();
    }

    /** Called only when returning home, not while editing or sharing. */
    void onHomeAfterExport() {
        long now = SystemClock.elapsedRealtime();
        if (!allowed() || openingPending || fullscreen || !foreground || !activity.hasWindowFocus() ||
            completedExports < 1 || interstitial == null ||
            now-startedAt < FIRST_AD_GRACE_MS ||
            (lastInterstitialAt != 0 && now-lastInterstitialAt < INTERSTITIAL_COOLDOWN_MS)) return;
        if (now-interstitialLoadedAt >= 3_300_000L) { interstitial = null; loadInterstitial(); return; }
        InterstitialAd ad = interstitial;
        interstitial = null;
        completedExports = 0;fullscreen=true;
        ad.setFullScreenContentCallback(new FullScreenContentCallback() {
            @Override public void onAdShowedFullScreenContent() {
                lastInterstitialAt = SystemClock.elapsedRealtime();
                android.util.Log.d("EsquelasAds", "Interstitial displayed at completed-design transition");
            }
            @Override public void onAdDismissedFullScreenContent() {
                fullscreen=false;createBannerIfAppropriate();loadInterstitial();
            }
            @Override public void onAdFailedToShowFullScreenContent(AdError error) {
                android.util.Log.w("EsquelasAds", "Interstitial failed to show: " + error.getCode());
                fullscreen=false;interstitialRetryAt=SystemClock.elapsedRealtime()+30000L;handler.postDelayed(retryInterstitial,30000L);
            }
        });
        try { ad.show(activity); } catch (RuntimeException error) {
            android.util.Log.w("EsquelasAds", "Interstitial could not open", error);
            fullscreen=false;if (!destroyed) loadInterstitial();
        }
    }

    void destroy() {
        destroyed = true;handler.removeCallbacksAndMessages(null);openingPending=false;openingAd=null;openingFinished=null;
        destroyBanner();
        bannerContainer = null;
        interstitial = null;
    }
}
