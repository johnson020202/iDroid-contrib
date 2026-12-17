// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.telephony.CellSignalStrength;
import android.telephony.PhoneStateListener;
import android.telephony.ServiceState;
import android.telephony.SignalStrength;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyDisplayInfo;
import android.telephony.TelephonyManager;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Mirrors Android's live cellular SIM state, signal strength (0..4 bars), carrier name,
 * service state, mobile data setting, and radio access technology (5G+/5G/LTE/4G/3G/E/GPRS)
 * over TelephonyLink (0x01xx frames) so SpringBoard's Status Bar and Control Center reflect
 * live cellular status.
 *
 * Strictly gated on READ_PHONE_STATE: when permission is absent or revoked, no cellular
 * listeners are registered and an unavailable snapshot is sent to the guest. Never reads or
 * transmits subscriber phone numbers or ICCIDs.
 */
final class CellStatusMonitor implements TelephonyLink.FrameHandler {
    private static final String TAG = "iDroidCellStatus";

    static final int REQUEST_PERMISSIONS = 411;

    private static CellStatusMonitor instance;

    private final Context app;
    private final Object lock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cell-status");
        t.setDaemon(true);
        return t;
    });

    // Each subscription owns its callback generation and last snapshot. Android's
    // subscription IDs stay on this side of the bridge.
    private static final class Line {
        final CellStatusState state = new CellStatusState();
        CellStatusState.Snapshot snapshot = CellStatusState.Snapshot.unavailable();
        Object subCallback;
        TelephonyManager subCallbackTm;
        ContentObserver mobileDataObserver;

        void reset() {
            state.reset();
            snapshot = CellStatusState.Snapshot.unavailable();
        }
    }

    private final Line primary = new Line();
    private final Line secondary = new Line();
    private boolean started;
    private boolean globalListenersRegistered;
    private SubscriptionManager.OnSubscriptionsChangedListener subListener;
    private BroadcastReceiver receiver;

    private String lastSimJson;
    private String lastSignalJson;
    private String lastDataJson;

    private CellStatusMonitor(Context c) {
        app = c;
    }

    static boolean isSupported(Context c) {
        PackageManager pm = c.getPackageManager();
        return pm != null && pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY);
    }

    static String[] missingPermissions(Context c) {
        if (c.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED) {
            return new String[]{Manifest.permission.READ_PHONE_STATE};
        }
        return new String[0];
    }

    static synchronized void start(Context c) {
        if (instance == null) instance = new CellStatusMonitor(c.getApplicationContext());
        instance.begin();
    }

    static synchronized void stop() {
        if (instance != null) instance.shutdown();
    }

    /** Re-checks permission and re-queries TelephonyManager (e.g., after Settings permission change). */
    static void refresh() {
        CellStatusMonitor cur;
        synchronized (CellStatusMonitor.class) {
            cur = instance;
        }
        if (cur != null) cur.reconcileAndPublish(true);
    }

    private void begin() {
        synchronized (lock) {
            if (started) return;
            started = true;
            lastSimJson = null;
            lastSignalJson = null;
            lastDataJson = null;
        }
        TelephonyLink.registerHandler(TelephonyLink.DOMAIN_STATUS, this);
        exec.execute(() -> syncStateAndPublish(true));
    }

    private void shutdown() {
        synchronized (lock) {
            if (!started) return;
            started = false;
            primary.reset();
            secondary.reset();
            lastSimJson = null;
            lastSignalJson = null;
            lastDataJson = null;
        }
        TelephonyLink.registerHandler(TelephonyLink.DOMAIN_STATUS, null);
        unregisterSubscriptionCallbacks(primary);
        unregisterSubscriptionCallbacks(secondary);
        unregisterGlobalListeners();
    }

    private void reconcileAndPublish(boolean force) {
        synchronized (lock) {
            if (!started) return;
        }
        exec.execute(() -> syncStateAndPublish(force));
    }

    private boolean hasPhoneStatePermission() {
        return app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("MissingPermission")
    private int[] activeLines() {
        SubscriptionManager sm = app.getSystemService(SubscriptionManager.class);
        if (sm != null) {
            try {
                List<SubscriptionInfo> active = sm.getActiveSubscriptionInfoList();
                if (active != null) {
                    // Android returns visible subscriptions ordered by slot, then ID.
                    int[] ids = new int[active.size()];
                    for (int i = 0; i < ids.length; ++i) {
                        SubscriptionInfo info = active.get(i);
                        ids[i] = info.getSimSlotIndex() < 0 ? -1 : info.getSubscriptionId();
                    }
                    return CellStatusState.selectLines(ids, SubscriptionManager.getDefaultDataSubscriptionId(),
                            SubscriptionManager.getDefaultVoiceSubscriptionId());
                }
            } catch (RuntimeException ignored) { }  // permission changed or telephony restarted
        }
        return new int[]{-1, -1};
    }

    private TelephonyManager telephonyManagerForSub(int subId) {
        TelephonyManager tm = app.getSystemService(TelephonyManager.class);
        return tm == null || subId < 0 ? null : tm.createForSubscriptionId(subId);
    }

    /** Reconcile the pair before sending either line. Called on exec. */
    private void syncStateAndPublish(boolean force) {
        synchronized (lock) {
            if (!started) return;
        }
        if (!hasPhoneStatePermission()) {
            synchronized (lock) {
                primary.reset();
                secondary.reset();
            }
            unregisterSubscriptionCallbacks(primary);
            unregisterSubscriptionCallbacks(secondary);
            unregisterGlobalListeners();
            publishSnapshot(CellStatusState.Snapshot.unavailable(), CellStatusState.Snapshot.unavailable(), force);
            return;
        }
        synchronized (lock) {
            if (!started) return;
            primary.state.setPermissionGranted(true);
            secondary.state.setPermissionGranted(true);
        }
        registerGlobalListeners();
        int[] ids = activeLines();
        boolean changed = bind(primary, ids[0]);
        changed |= bind(secondary, ids[1]);
        readLine(primary, ids[0]);
        readLine(secondary, ids[1]);
        publishPair(force || changed);
    }

    private boolean bind(Line line, int subId) {
        long gen;
        synchronized (lock) {
            if (!started || !line.state.isPermissionGranted() || line.state.activeSubId() == subId)
                return false;
            gen = line.state.switchSubscription(subId);
            line.snapshot = CellStatusState.Snapshot.unavailable();
        }
        unregisterSubscriptionCallbacks(line);
        if (subId >= 0) registerSubscriptionCallbacks(line, subId, gen);
        return true;
    }

    private void publishPair(boolean force) {
        if (!hasPhoneStatePermission()) {
            syncStateAndPublish(true);
            return;
        }
        synchronized (lock) {
            if (!started || !primary.state.isPermissionGranted()) return;
            publishSnapshot(primary.snapshot, secondary.snapshot, force);
        }
    }

    private void registerGlobalListeners() {
        synchronized (lock) {
            if (!started || !primary.state.isPermissionGranted() || globalListenersRegistered) return;
            globalListenersRegistered = true;
        }

        SubscriptionManager sm = app.getSystemService(SubscriptionManager.class);
        if (sm != null) {
            if (Build.VERSION.SDK_INT >= 30) {
                registerSubListenerApi30(sm);
            } else {
                registerSubListenerLegacy(sm);
            }
        }

        BroadcastReceiver r = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                reconcileAndPublish(false);
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
        f.addAction("android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED");
        f.addAction("android.intent.action.ACTION_DEFAULT_VOICE_SUBSCRIPTION_CHANGED");
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // These protected broadcasts may come from the telephony UID. Ignore
                // extras and always re-read the platform's active subscription list.
                app.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(r, f);
            }
            synchronized (lock) {
                if (!started || !primary.state.isPermissionGranted()) {
                    try { app.unregisterReceiver(r); } catch (IllegalArgumentException ignored) { }
                } else {
                    receiver = r;
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot register cellular status broadcast receiver", e);
        }
    }

    @TargetApi(30)
    private void registerSubListenerApi30(SubscriptionManager sm) {
        SubscriptionManager.OnSubscriptionsChangedListener listener =
                new SubscriptionManager.OnSubscriptionsChangedListener() {
                    @Override
                    public void onSubscriptionsChanged() {
                        reconcileAndPublish(false);
                    }
                };
        try {
            sm.addOnSubscriptionsChangedListener(exec, listener);
            synchronized (lock) {
                if (!started || !primary.state.isPermissionGranted()) {
                    try { sm.removeOnSubscriptionsChangedListener(listener); } catch (RuntimeException ignored) { }
                } else {
                    subListener = listener;
                }
            }
        } catch (SecurityException e) {
            Log.w(TAG, "Subscription listener requires READ_PHONE_STATE");
        }
    }

    @SuppressWarnings("deprecation")
    private void registerSubListenerLegacy(SubscriptionManager sm) {
        // On API 26-29, OnSubscriptionsChangedListener creates an internal Handler on the
        // calling thread's Looper; construct and register it on the main Looper.
        mainHandler.post(() -> {
            synchronized (lock) {
                if (!started || !primary.state.isPermissionGranted() || subListener != null) return;
            }
            SubscriptionManager.OnSubscriptionsChangedListener listener =
                    new SubscriptionManager.OnSubscriptionsChangedListener() {
                        @Override
                        public void onSubscriptionsChanged() {
                            reconcileAndPublish(false);
                        }
                    };
            try {
                sm.addOnSubscriptionsChangedListener(listener);
                synchronized (lock) {
                    if (!started || !primary.state.isPermissionGranted()) {
                        try { sm.removeOnSubscriptionsChangedListener(listener); } catch (RuntimeException ignored) { }
                    } else {
                        subListener = listener;
                    }
                }
            } catch (SecurityException e) {
                Log.w(TAG, "Legacy subscription listener requires READ_PHONE_STATE");
            } catch (RuntimeException e) {
                Log.w(TAG, "Cannot register legacy subscription listener", e);
            }
        });
    }

    private void unregisterGlobalListeners() {
        SubscriptionManager.OnSubscriptionsChangedListener sl;
        BroadcastReceiver r;
        synchronized (lock) {
            globalListenersRegistered = false;
            sl = subListener;
            subListener = null;
            r = receiver;
            receiver = null;
        }
        if (sl != null) {
            SubscriptionManager sm = app.getSystemService(SubscriptionManager.class);
            if (sm != null) {
                if (Build.VERSION.SDK_INT >= 30) {
                    try { sm.removeOnSubscriptionsChangedListener(sl); } catch (RuntimeException ignored) { }
                } else {
                    mainHandler.post(() -> {
                        try { sm.removeOnSubscriptionsChangedListener(sl); } catch (RuntimeException ignored) { }
                    });
                }
            }
        }
        if (r != null) {
            try {
                app.unregisterReceiver(r);
            } catch (IllegalArgumentException ignored) { }
        }
    }

    private void registerSubscriptionCallbacks(Line line, int subId, long gen) {
        TelephonyManager tm = telephonyManagerForSub(subId);
        if (tm != null) {
            if (Build.VERSION.SDK_INT >= 31) {
                registerApi31Callback(line, tm, subId, gen);
            } else {
                registerLegacyPhoneStateListener(line, tm, subId, gen);
            }
        }
        if (line == primary) registerMobileDataObserver(line, subId, gen);
    }

    @TargetApi(31)
    private void registerApi31Callback(Line line, TelephonyManager tm, int subId, long gen) {
        class Callback extends TelephonyCallback implements
                TelephonyCallback.SignalStrengthsListener,
                TelephonyCallback.ServiceStateListener,
                TelephonyCallback.DisplayInfoListener,
                TelephonyCallback.UserMobileDataStateListener {
            @Override
            public void onSignalStrengthsChanged(SignalStrength s) {
                handleSignalStrength(line, subId, gen, s);
            }

            @Override
            public void onServiceStateChanged(ServiceState ss) {
                handleServiceState(line, subId, gen, ss);
            }

            @Override
            public void onDisplayInfoChanged(TelephonyDisplayInfo info) {
                if (info == null) return;
                handleDisplayInfo(line, subId, gen, info.getNetworkType(), info.getOverrideNetworkType());
            }

            @Override
            public void onUserMobileDataStateChanged(boolean enabled) {
                handleMobileDataCallback(line, subId, gen, enabled);
            }
        }
        Callback cb = new Callback();
        try {
            tm.registerTelephonyCallback(exec, cb);
            synchronized (lock) {
                if (!started || !line.state.isPermissionGranted() || line.state.generation() != gen) {
                    try { tm.unregisterTelephonyCallback(cb); } catch (RuntimeException ignored) { }
                } else {
                    line.subCallback = cb;
                    line.subCallbackTm = tm;
                }
            }
        } catch (SecurityException e) {
            Log.w(TAG, "TelephonyCallback denied despite READ_PHONE_STATE check", e);
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot register TelephonyCallback", e);
        }
    }

    @SuppressWarnings("deprecation")
    private void registerLegacyPhoneStateListener(Line line, TelephonyManager tm, int subId, long gen) {
        // On API 26-30, PhoneStateListener requires a thread with a prepared Looper.
        mainHandler.post(() -> {
            synchronized (lock) {
                if (!started || !line.state.isPermissionGranted() || line.state.generation() != gen) return;
            }
            class Legacy extends PhoneStateListener {
                @Override
                public void onSignalStrengthsChanged(SignalStrength s) {
                    exec.execute(() -> handleSignalStrength(line, subId, gen, s));
                }

                @Override
                public void onServiceStateChanged(ServiceState ss) {
                    exec.execute(() -> handleServiceState(line, subId, gen, ss));
                }

                @Override
                public void onDataConnectionStateChanged(int dataState, int networkType) {
                    if (Build.VERSION.SDK_INT < 30)
                        exec.execute(() -> handleDisplayInfo(line, subId, gen, networkType, CellStatusState.OVERRIDE_NONE));
                }
            }
            @TargetApi(30)
            class Display extends Legacy {
                @Override public void onDisplayInfoChanged(TelephonyDisplayInfo info) {
                    if (info != null) exec.execute(() -> handleDisplayInfo(line, subId, gen,
                            info.getNetworkType(), info.getOverrideNetworkType()));
                }
            }
            PhoneStateListener psl = Build.VERSION.SDK_INT >= 30 ? new Display() : new Legacy();
            int events = PhoneStateListener.LISTEN_SIGNAL_STRENGTHS
                    | PhoneStateListener.LISTEN_SERVICE_STATE
                    | (Build.VERSION.SDK_INT >= 30 ? PhoneStateListener.LISTEN_DISPLAY_INFO_CHANGED
                    : PhoneStateListener.LISTEN_DATA_CONNECTION_STATE);
            try {
                tm.listen(psl, events);
                synchronized (lock) {
                    if (!started || !line.state.isPermissionGranted() || line.state.generation() != gen) {
                        try { tm.listen(psl, PhoneStateListener.LISTEN_NONE); } catch (RuntimeException ignored) { }
                    } else {
                        line.subCallback = psl;
                        line.subCallbackTm = tm;
                    }
                }
            } catch (SecurityException e) {
                Log.w(TAG, "PhoneStateListener denied despite READ_PHONE_STATE check", e);
            } catch (RuntimeException e) {
                Log.w(TAG, "Cannot register legacy PhoneStateListener", e);
            }
        });
    }

    private void registerMobileDataObserver(Line line, int subId, long gen) {
        ContentResolver cr = app.getContentResolver();
        if (cr == null) return;
        ContentObserver obs = new ContentObserver(mainHandler) {
            @Override
            public void onChange(boolean selfChange) {
                exec.execute(() -> {
                    synchronized (lock) {
                        if (!started || !line.state.isPermissionGranted() || line.state.generation() != gen) return;
                    }
                    publishLive(line, subId);
                });
            }
        };
        try {
            Uri globalUri = Settings.Global.getUriFor("mobile_data");
            if (globalUri != null) cr.registerContentObserver(globalUri, false, obs);
            if (subId >= 0) {
                Uri subUri = Settings.Global.getUriFor("mobile_data" + subId);
                if (subUri != null) cr.registerContentObserver(subUri, false, obs);
            }
            synchronized (lock) {
                if (!started || !line.state.isPermissionGranted() || line.state.generation() != gen) {
                    try { cr.unregisterContentObserver(obs); } catch (RuntimeException ignored) { }
                } else {
                    line.mobileDataObserver = obs;
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot register mobile_data observer", e);
        }
    }

    @SuppressWarnings("deprecation")
    private void unregisterSubscriptionCallbacks(Line line) {
        Object cb;
        TelephonyManager tm;
        ContentObserver obs;
        synchronized (lock) {
            cb = line.subCallback;
            line.subCallback = null;
            tm = line.subCallbackTm;
            line.subCallbackTm = null;
            obs = line.mobileDataObserver;
            line.mobileDataObserver = null;
        }
        if (cb != null && tm != null) {
            if (Build.VERSION.SDK_INT >= 31 && cb instanceof TelephonyCallback) {
                try {
                    tm.unregisterTelephonyCallback((TelephonyCallback) cb);
                } catch (RuntimeException ignored) { }
            } else if (cb instanceof PhoneStateListener) {
                final PhoneStateListener psl = (PhoneStateListener) cb;
                mainHandler.post(() -> {
                    try {
                        tm.listen(psl, PhoneStateListener.LISTEN_NONE);
                    } catch (RuntimeException ignored) { }
                });
            }
        }
        if (obs != null) {
            ContentResolver cr = app.getContentResolver();
            if (cr != null) {
                try {
                    cr.unregisterContentObserver(obs);
                } catch (RuntimeException ignored) { }
            }
        }
    }

    private void handleSignalStrength(Line line, int subId, long gen, SignalStrength s) {
        if (s == null) return;
        int lvl = Math.max(0, Math.min(4, s.getLevel()));
        int measuredDbm = CellStatusState.DEFAULT_DBM;
        if (Build.VERSION.SDK_INT >= 29) {
            List<CellSignalStrength> cells = s.getCellSignalStrengths();
            if (cells != null && !cells.isEmpty()) {
                int v = cells.get(0).getDbm();
                if (v < 0 && v > -150) measuredDbm = v;
            }
        }
        boolean accepted;
        synchronized (lock) {
            accepted = line.state.onSignalStrength(subId, gen, lvl, measuredDbm);
        }
        if (accepted) publishLive(line, subId);
    }

    private void handleServiceState(Line line, int subId, long gen, ServiceState ss) {
        if (ss == null) return;
        boolean accepted;
        synchronized (lock) {
            accepted = line.state.onServiceState(
                    subId, gen,
                    ss.getState(),
                    ss.getRoaming(),
                    ss.getOperatorAlphaShort(),
                    ss.getOperatorAlphaLong(),
                    ss.getOperatorNumeric());
        }
        if (accepted) publishLive(line, subId);
    }

    private void handleDisplayInfo(Line line, int subId, long gen, int netType, int overrideType) {
        boolean accepted;
        synchronized (lock) {
            accepted = line.state.onDisplayInfo(subId, gen, netType, overrideType);
        }
        if (accepted) publishLive(line, subId);
    }

    private void handleMobileDataCallback(Line line, int subId, long gen, boolean enabled) {
        boolean accepted;
        synchronized (lock) {
            accepted = line.state.onMobileDataState(subId, gen, enabled);
        }
        if (accepted) publishLive(line, subId);
    }

    @Override
    public void onFrame(int type, int flags, byte[] payload) {
        // Cellular status is host -> guest only.
    }

    @Override
    public void onGuestConnected() {
        reconcileAndPublish(true);
    }

    private boolean isAirplaneMode() {
        return Settings.Global.getInt(app.getContentResolver(),
                Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
    }

    @SuppressLint("MissingPermission")
    private boolean readMobileDataEnabled(TelephonyManager tm, int subId, boolean[] outKnown) {
        if (tm != null) {
            try {
                boolean enabled = tm.isDataEnabled();
                outKnown[0] = true;
                return enabled;
            } catch (RuntimeException ignored) { }
        }
        ContentResolver cr = app.getContentResolver();
        if (cr != null) {
            if (subId >= 0) {
                int v = Settings.Global.getInt(cr, "mobile_data" + subId, -1);
                if (v != -1) {
                    outKnown[0] = true;
                    return v != 0;
                }
            }
            int v = Settings.Global.getInt(cr, "mobile_data", -1);
            if (v != -1) {
                outKnown[0] = true;
                return v != 0;
            }
        }
        outKnown[0] = false;
        return false;
    }

    @SuppressLint("MissingPermission")
    private void publishLive(Line line, int subId) {
        if (hasPhoneStatePermission()) readLine(line, subId);
        publishPair(false);
    }

    @SuppressLint("MissingPermission")
    private void readLine(Line line, int subId) {
        if (subId < 0) return;
        TelephonyManager tm = telephonyManagerForSub(subId);
        CellStatusState.PollReadings poll = new CellStatusState.PollReadings();
        poll.airplaneMode = isAirplaneMode();
        poll.sdkInt = Build.VERSION.SDK_INT;

        if (tm != null) {
            try {
                String s = tm.getSimOperator();
                if (s != null) poll.simOperator = s;
            } catch (SecurityException ignored) { }
            try {
                String s = tm.getSimOperatorName();
                if (s != null) poll.simOperatorName = s;
            } catch (SecurityException ignored) { }
            try {
                String s = tm.getNetworkOperator();
                if (s != null) poll.netOperator = s;
            } catch (SecurityException ignored) { }
            try {
                String s = tm.getNetworkOperatorName();
                if (s != null) poll.netOperatorName = s;
            } catch (SecurityException ignored) { }
            try {
                String s = tm.getNetworkCountryIso();
                if (s == null || s.isEmpty()) s = tm.getSimCountryIso();
                if (s != null) poll.isoCountry = s.toLowerCase(Locale.US);
            } catch (SecurityException ignored) { }
            try {
                poll.polledNetworkType = tm.getDataNetworkType();
            } catch (SecurityException ignored) { }
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    SignalStrength ss = tm.getSignalStrength();
                    if (ss != null) {
                        poll.hasPolledBars = true;
                        poll.polledBars = Math.max(0, Math.min(4, ss.getLevel()));
                    }
                } catch (SecurityException ignored) { }
            }
        }

        if (line == primary) {
            boolean[] dataKnown = new boolean[1];
            poll.polledMobileDataEnabled = readMobileDataEnabled(tm, subId, dataKnown);
            poll.hasPolledMobileData = dataKnown[0];
        }

        // Enrich carrier name / country / MCC+MNC from SubscriptionManager (never phone number or ICCID).
        SubscriptionManager sm = app.getSystemService(SubscriptionManager.class);
        if (sm != null) {
            try {
                SubscriptionInfo chosen = sm.getActiveSubscriptionInfo(subId);
                // A removal can race the subscription-change notification. Do not keep
                // the previous reading (or poll the default slot) for a missing line.
                if (chosen != null && chosen.getSimSlotIndex() >= 0) {
                    if (tm != null) poll.simState = tm.getSimState(chosen.getSimSlotIndex());
                    if (chosen.getCarrierName() != null && chosen.getCarrierName().length() > 0) {
                        poll.simOperatorName = chosen.getCarrierName().toString();
                    }
                    if (poll.isoCountry.isEmpty() && chosen.getCountryIso() != null) {
                        poll.isoCountry = chosen.getCountryIso().toLowerCase(Locale.US);
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        String m = chosen.getMccString();
                        String n = chosen.getMncString();
                        if (m != null && n != null && poll.simOperator.isEmpty()) {
                            poll.simOperator = m + n;
                        }
                    }
                }
            } catch (SecurityException ignored) { }
        }

        synchronized (lock) {
            if (!started || !line.state.isPermissionGranted() || subId != line.state.activeSubId()) return;
            line.snapshot = line.state.buildSnapshot(poll);
        }
    }

    private void publishSnapshot(CellStatusState.Snapshot snap, CellStatusState.Snapshot second, boolean force) {
        try {
            JSONObject simJson = new JSONObject();
            simJson.put("present", snap.present);
            simJson.put("ready", snap.ready);
            simJson.put("slot", 1);
            simJson.put("dataReady", snap.dataReady);
            simJson.put("carrierName", snap.carrierName);
            simJson.put("operatorName", snap.operatorName);
            simJson.put("mcc", snap.mcc);
            simJson.put("mnc", snap.mnc);
            simJson.put("isoCountry", snap.isoCountry);

            JSONObject sigJson = new JSONObject();
            sigJson.put("bars", snap.bars);
            sigJson.put("maxBars", snap.maxBars);
            sigJson.put("dbm", snap.dbm);
            sigJson.put("inService", snap.inService);
            sigJson.put("emergencyOnly", snap.emergencyOnly);
            sigJson.put("roaming", snap.roaming);
            sigJson.put("airplaneMode", snap.airplaneMode);
            // One signal frame replaces both indicators, including removal of SIM two.
            if (second.present) {
                JSONObject other = new JSONObject();
                other.put("carrierName", second.carrierName);
                other.put("bars", second.bars);
                other.put("inService", second.inService);
                other.put("emergencyOnly", second.emergencyOnly);
                sigJson.put("second", other);
            }

            JSONObject dataJson = new JSONObject();
            dataJson.put("attached", snap.dataAttached);
            dataJson.put("cellularDataPossible", snap.cellularDataPossible);
            dataJson.put("mobileDataEnabled", snap.mobileDataEnabled);
            dataJson.put("networkType", snap.networkType);
            dataJson.put("androidNetworkType", snap.androidNetworkType);
            dataJson.put("overrideNetworkType", snap.overrideNetworkType);
            dataJson.put("roaming", snap.roaming);

            sendIfChanged(TelephonyLink.MSG_SIM_STATE, simJson, force, 0);
            sendIfChanged(TelephonyLink.MSG_SIGNAL_STATE, sigJson, force, 1);
            sendIfChanged(TelephonyLink.MSG_DATA_STATUS, dataJson, force, 2);
        } catch (JSONException e) {
            Log.e(TAG, "Failed to serialize cellular status", e);
        }
    }

    private void sendIfChanged(int msgType, JSONObject obj, boolean force, int slot) {
        String s = obj.toString();
        synchronized (lock) {
            if (!started) return;
            String prev = slot == 0 ? lastSimJson : (slot == 1 ? lastSignalJson : lastDataJson);
            if (!force && s.equals(prev)) return;
            if (!TelephonyLink.sendJson(msgType, obj)) return;
            if (slot == 0) lastSimJson = s;
            else if (slot == 1) lastSignalJson = s;
            else lastDataJson = s;
        }
    }
}
