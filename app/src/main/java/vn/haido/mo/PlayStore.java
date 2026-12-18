package vn.haido.mo;

import android.app.Activity;
import android.content.SharedPreferences;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryPurchasesParams;

import org.json.JSONObject;

import java.util.Collections;
import java.util.List;

/**
 * Ban CH Play: dung thu 15 ngay tu lan mo dau tien, sau do dang ky goi nam qua Google Play Billing.
 * Goi tu JavaScript qua doi tuong window.PlayStore:
 *   PlayStore.status()     -> JSON {play, active, trialStart, trialDays, price}
 *   PlayStore.subscribe()  -> mo man hinh thanh toan Google Play
 *   PlayStore.refresh()    -> kiem tra lai goi da mua
 *   PlayStore.manage()     -> mo trang quan ly goi dang ky tren CH Play
 * Ket qua bao ve trang qua window.onPlayStatus(json).
 * Ma san pham goi nam tren Play Console: "goi_nam".
 */
public class PlayStore {
    public static final String PRODUCT_ID = "goi_nam";
    public static final int TRIAL_DAYS = 15;

    private final Activity act;
    private final WebView web;
    private final SharedPreferences sp;
    private BillingClient client;
    private ProductDetails details;

    public PlayStore(Activity act, WebView web) {
        this.act = act;
        this.web = web;
        this.sp = act.getSharedPreferences("playstore", Activity.MODE_PRIVATE);
        if (!sp.contains("trialStart")) sp.edit().putLong("trialStart", System.currentTimeMillis()).apply();
        client = BillingClient.newBuilder(act)
                .setListener((res, purchases) -> {
                    if (res.getResponseCode() == BillingClient.BillingResponseCode.OK && purchases != null) handle(purchases);
                    else if (res.getResponseCode() != BillingClient.BillingResponseCode.USER_CANCELED) notifyJs("Thanh toán chưa thành công (" + res.getResponseCode() + ")");
                })
                .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
                .build();
        connect();
    }

    private int retry = 0;
    private boolean closed = false;
    private final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());

    private void connect() {
        if (closed) return;
        try {
            client.startConnection(new BillingClientStateListener() {
                @Override public void onBillingSetupFinished(BillingResult r) {
                    if (r.getResponseCode() == BillingClient.BillingResponseCode.OK) { retry = 0; queryPurchases(); queryDetails(); }
                    else reconnectLater();
                }
                // Dịch vụ Google Play bị ngắt (cập nhật CH Play, máy thiếu bộ nhớ…): tự nối lại, giãn dần 2 s → 1 phút
                @Override public void onBillingServiceDisconnected() { reconnectLater(); }
            });
        } catch (Exception e) { reconnectLater(); }
    }

    private void reconnectLater() {
        if (closed) return;
        long d = Math.min(60000L, 2000L << Math.min(retry++, 5));
        h.removeCallbacksAndMessages(null);
        h.postDelayed(() -> { if (!closed && !client.isReady()) connect(); }, d);
    }

    /** Gọi khi app quay lại (onResume): kiểm tra lại gói (hết hạn / huỷ / vừa mua trên máy khác). */
    void onResume() {
        if (closed) return;
        if (client.isReady()) queryPurchases(); else connect();
    }

    /** Gọi trong onDestroy: đóng kết nối Google Play Billing. */
    void destroy() {
        closed = true;
        h.removeCallbacksAndMessages(null);
        try { client.endConnection(); } catch (Exception ignored) {}
    }

    private static boolean isOurs(Purchase p) {
        return p.getProducts() != null && p.getProducts().contains(PRODUCT_ID);
    }

    private void queryPurchases() {
        client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build(),
                (r, list) -> {
                    if (r.getResponseCode() != BillingClient.BillingResponseCode.OK) return;
                    boolean active = false;
                    for (Purchase p : list) if (isOurs(p) && p.getPurchaseState() == Purchase.PurchaseState.PURCHASED) active = true;
                    sp.edit().putBoolean("active", active).apply();
                    handle(list);
                });
    }

    private void queryDetails() {
        QueryProductDetailsParams q = QueryProductDetailsParams.newBuilder().setProductList(Collections.singletonList(
                QueryProductDetailsParams.Product.newBuilder().setProductId(PRODUCT_ID).setProductType(BillingClient.ProductType.SUBS).build())).build();
        client.queryProductDetailsAsync(q, (r, res) -> {
            List<ProductDetails> l = res.getProductDetailsList();
            if (l != null && !l.isEmpty()) {
                details = l.get(0);
                try {
                    String price = details.getSubscriptionOfferDetails().get(0).getPricingPhases().getPricingPhaseList()
                            .get(details.getSubscriptionOfferDetails().get(0).getPricingPhases().getPricingPhaseList().size() - 1).getFormattedPrice();
                    sp.edit().putString("price", price).apply();
                } catch (Exception ignored) { }
                notifyJs(null);
            }
        });
    }

    private void handle(List<Purchase> list) {
        boolean active = sp.getBoolean("active", false);
        for (Purchase p : list) {
            if (!isOurs(p) || p.getPurchaseState() != Purchase.PurchaseState.PURCHASED) continue;
            active = true;
            if (!p.isAcknowledged()) {
                client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(p.getPurchaseToken()).build(), r -> { });
            }
        }
        sp.edit().putBoolean("active", active).apply();
        notifyJs(null);
    }

    private String statusJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("play", true);
            o.put("active", sp.getBoolean("active", false));
            o.put("trialStart", sp.getLong("trialStart", System.currentTimeMillis()));
            o.put("trialDays", TRIAL_DAYS);
            o.put("price", sp.getString("price", ""));
            return o.toString();
        } catch (Exception e) { return "{\"play\":true}"; }
    }

    private void notifyJs(String msg) {
        final String js = "window.onPlayStatus&&window.onPlayStatus(" + statusJson() + "," + JSONObject.quote(msg == null ? "" : msg) + ")";
        act.runOnUiThread(() -> { if (web != null) web.evaluateJavascript(js, null); });
    }

    @JavascriptInterface public String status() { return statusJson(); }

    /** Ngày bắt đầu dùng thử theo máy chủ bản quyền (theo ID máy): gỡ cài đặt / xoá dữ liệu không làm mới được 15 ngày.
     *  Chỉ nhận ngày SỚM hơn ngày đang lưu, không bao giờ kéo dài dùng thử. */
    @JavascriptInterface public void setTrialStart(double ms) {
        long v = (long) ms, cur = sp.getLong("trialStart", System.currentTimeMillis());
        if (v > 0 && v < cur) { sp.edit().putLong("trialStart", v).apply(); notifyJs(null); }
    }

    @JavascriptInterface public void refresh() {
        act.runOnUiThread(() -> { if (client.isReady()) { queryPurchases(); queryDetails(); } else connect(); });
    }

    @JavascriptInterface public void subscribe() {
        act.runOnUiThread(() -> {
            if (!client.isReady()) { connect(); notifyJs("Đang kết nối Google Play, vui lòng thử lại sau vài giây"); return; }
            if (details == null || details.getSubscriptionOfferDetails() == null || details.getSubscriptionOfferDetails().isEmpty()) {
                queryDetails(); notifyJs("Chưa tải được gói năm từ Google Play, vui lòng thử lại"); return;
            }
            String token = details.getSubscriptionOfferDetails().get(0).getOfferToken();
            BillingFlowParams f = BillingFlowParams.newBuilder().setProductDetailsParamsList(Collections.singletonList(
                    BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details).setOfferToken(token).build())).build();
            client.launchBillingFlow(act, f);
        });
    }

    @JavascriptInterface public void manage() {
        act.runOnUiThread(() -> {
            try {
                act.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(
                        "https://play.google.com/store/account/subscriptions?sku=" + PRODUCT_ID + "&package=" + act.getPackageName())));
            } catch (Exception ignored) { }
        });
    }
}
