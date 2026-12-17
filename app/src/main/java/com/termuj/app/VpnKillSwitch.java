package com.termuj.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termuj.R;
import com.termuj.shared.logger.Logger;
import com.termuj.shared.settings.preferences.TermuxAppSharedPreferences;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Kills every other process running under the app's uid (all shells and programs started from
 * the terminal, and plugins sharing the uid) as soon as the app's default network changes, so that
 * they can not keep talking to the network outside the trusted VPN they were started on.
 *
 * Killing needs no lookup at all: any change of the default network kills (so does switching
 * between VPNs), only capability updates of the same network don't. Starting processes is where
 * the VPN is checked: while the setting is enabled, {@link TermuxService} refuses every new session
 * and task unless the default network is a VPN of a trusted VPN app
 * ({@link TermuxAppSharedPreferences#getTrustedVpnPackages()}; an empty list trusts no VPN at all),
 * so with no trusted VPN at app start not even the shell is started.
 *
 * The {@link TermuxAppSharedPreferences#shouldKillProcessesOnVpnDisconnect()} setting is cached in
 * memory and updated when it is changed, so toggling it takes effect immediately.
 *
 * This is a reactive measure: there is a short window (normally milliseconds) between the network
 * change and the processes being killed. For a leak-proof setup also enable the kernel "require VPN"
 * lock (see {@link ForcedVpnMonitor}).
 */
public final class VpnKillSwitch {

    private static final String LOG_TAG = "VpnKillSwitch";

    private static boolean sStarted;
    private static volatile VpnKillSwitch sInstance;

    /** Prefix ConnectivityService puts before the VPN app package in the VPN's legacy NetworkInfo extra info. */
    private static final String VPN_EXTRA_INFO_PREFIX = "VPN:";

    private final Context mContext;
    private final ConnectivityManager mConnectivityManager;
    private Handler mHandler;

    /** Only accessed from the callback handler thread. */
    private Network mCurrentDefault;

    private VpnKillSwitch(Context context, ConnectivityManager connectivityManager) {
        mContext = context.getApplicationContext();
        mConnectivityManager = connectivityManager;
    }

    public static synchronized void start(@NonNull Context context) {
        if (sStarted) return;

        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            Logger.logError(LOG_TAG, "ConnectivityManager not available, VPN kill switch disabled");
            return;
        }

        try {
            VpnKillSwitch killSwitch = new VpnKillSwitch(context, cm);
            killSwitch.register();
            sInstance = killSwitch;
            sStarted = true;
        } catch (RuntimeException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to register default network callback", e);
        }

        final Context appContext = context.getApplicationContext();
        sAppContext = appContext;
        isKillSwitchEnabled(appContext); // load the cached setting before any network callback
        ForcedVpnMonitor.start(Process.myUid(), forced -> onForcedVpnStateChanged(appContext, forced));
    }



    /*
     * Forced VPN ("require VPN" lock for the app uid, see ForcedVpnMonitor) warnings.
     *
     * Warnings are shown as dialogs in TermuxActivity while it is visible. A warning raised while it
     * is not visible is kept and shown when the user comes back to it; the app never brings itself
     * to the foreground.
     */

    /** Shows a warning dialog. Implemented by the visible TermuxActivity. */
    public interface WarningPresenter {
        /** {@code retry}, if not null, is run when the user presses Retry (the dialog is dismissed). */
        void showVpnWarning(int titleResId, int messageResId, Runnable retry);
    }

    /** Application context, set by {@link #start(Context)}. */
    private static volatile Context sAppContext;

    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());

    /** Last known forced VPN state, {@code null} if unknown. */
    private static volatile Boolean sForcedVpn;
    /** The user chose to start anyway without forced VPN; don't ask again for this process. */
    private static volatile boolean sForcedVpnMissingAcknowledged;

    /** Main thread only. */
    private static WarningPresenter sWarningPresenter;
    private static final Set<Integer> sPendingWarnings = new LinkedHashSet<>();
    private static final int WARNING_FORCED_VPN_REMOVED = 0;
    private static final int WARNING_LEAK_AFTER_DISCONNECT = 1;
    private static final int WARNING_FORCED_VPN_UNREADABLE = 2;
    private static final int WARNING_LEAK_UNVERIFIED = 3;
    private static final int WARNING_PROCESSES_KILLED = 4;

    /** Called on the main thread when TermuxActivity becomes visible ({@code presenter}) or hidden ({@code null}). */
    public static void setWarningPresenter(WarningPresenter presenter) {
        sWarningPresenter = presenter;
        if (presenter == null) return;
        for (int warning : sPendingWarnings)
            showWarning(presenter, warning);
        sPendingWarnings.clear();
    }

    /** Result of {@link #checkForcedVpnForStartup}. */
    public static final int FORCED_VPN_OK = 0;
    /** The kernel "require VPN" lock is not enabled for the app. */
    public static final int FORCED_VPN_MISSING = 1;
    /** Whether the lock is enabled can't be read (the routing rules couldn't be read). */
    public static final int FORCED_VPN_UNREADABLE = 2;

    /**
     * Whether to ask the user before starting the first shell because the kernel "require VPN" lock
     * is not enabled for the app, or can't be read: only while the kill switch is enabled and the
     * user hasn't already chosen to start anyway.
     */
    public static int checkForcedVpnForStartup(@NonNull Context context) {
        if (sForcedVpnMissingAcknowledged || !isKillSwitchEnabled(context)) return FORCED_VPN_OK;
        Boolean forced = ForcedVpnMonitor.queryForced(Process.myUid());
        if (forced == null) return FORCED_VPN_UNREADABLE;
        return forced ? FORCED_VPN_OK : FORCED_VPN_MISSING;
    }

    public static void acknowledgeForcedVpnMissing() {
        sForcedVpnMissingAcknowledged = true;
    }

    private static void onForcedVpnStateChanged(Context context, Boolean forced) {
        Boolean previous = sForcedVpn;
        sForcedVpn = forced;
        if (!Boolean.TRUE.equals(previous) || Boolean.TRUE.equals(forced) || !isKillSwitchEnabled(context)) return;
        if (forced == null) {
            // The monitor failed: whether the lock is still there can't be told anymore.
            Logger.logInfo(LOG_TAG, "Forced VPN state for the app uid can no longer be read");
            raiseWarning(WARNING_FORCED_VPN_UNREADABLE);
        } else {
            Logger.logInfo(LOG_TAG, "Forced VPN was removed for the app uid");
            raiseWarning(WARNING_FORCED_VPN_REMOVED);
        }
    }

    private static void raiseWarning(int warning) {
        sMainHandler.post(() -> {
            if (sWarningPresenter != null)
                showWarning(sWarningPresenter, warning);
            else
                sPendingWarnings.add(warning);
        });
    }

    private static void showWarning(WarningPresenter presenter, int warning) {
        if (warning == WARNING_FORCED_VPN_REMOVED)
            presenter.showVpnWarning(R.string.title_forced_vpn_removed, R.string.msg_forced_vpn_removed,
                VpnKillSwitch::recheckForcedVpn);
        else if (warning == WARNING_LEAK_AFTER_DISCONNECT)
            presenter.showVpnWarning(R.string.title_vpn_leak_possible, R.string.msg_vpn_leak_possible, null);
        else if (warning == WARNING_FORCED_VPN_UNREADABLE)
            presenter.showVpnWarning(R.string.title_forced_vpn_unreadable, R.string.msg_forced_vpn_no_longer_readable,
                VpnKillSwitch::recheckForcedVpn);
        else if (warning == WARNING_LEAK_UNVERIFIED)
            presenter.showVpnWarning(R.string.title_vpn_leak_possible, R.string.msg_vpn_leak_unverified, null);
        else if (warning == WARNING_PROCESSES_KILLED)
            presenter.showVpnWarning(R.string.title_vpn_kill_switch_triggered, R.string.msg_vpn_kill_switch_triggered, null);
    }

    /**
     * Retry from a forced VPN warning: read the lock again (off the main thread, it does netlink
     * I/O). If it is back, say so; otherwise show the matching warning again.
     */
    private static void recheckForcedVpn() {
        Thread thread = new Thread(() -> {
            Boolean forced = ForcedVpnMonitor.queryForced(Process.myUid());
            Logger.logInfo(LOG_TAG, "Forced VPN re-checked on user retry: " + forced);
            if (Boolean.TRUE.equals(forced)) {
                Context context = sAppContext;
                if (context != null)
                    Logger.showToast(context, context.getString(R.string.msg_forced_vpn_restored), true);
            } else {
                raiseWarning(forced == null ? WARNING_FORCED_VPN_UNREADABLE : WARNING_FORCED_VPN_REMOVED);
            }
        }, "ForcedVpnRecheck");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * The kill switch setting, cached in memory so that deciding to kill reads a field instead of
     * the preferences. Loaded once, then updated by {@link #onKillSwitchSettingChanged(boolean)},
     * called by the only writer of the setting (the settings screen).
     */
    private static volatile Boolean sKillSwitchEnabled;

    public static boolean isKillSwitchEnabled(@NonNull Context context) {
        Boolean enabled = sKillSwitchEnabled;
        if (enabled != null) return enabled;
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context);
        enabled = preferences != null && preferences.shouldKillProcessesOnVpnDisconnect();
        sKillSwitchEnabled = enabled;
        return enabled;
    }

    /** Called after the kill switch setting was changed and saved. */
    public static void onKillSwitchSettingChanged(boolean enabled) {
        sKillSwitchEnabled = enabled;
    }

    /**
     * Immediate (non-waiting) check whether starting a new process must be refused: the kill switch
     * is enabled and the app's default network is not a VPN of a trusted app, including a VPN whose
     * app can't be read right now. Used by {@link TermuxService} for every new session and task;
     * interactive paths first wait for an unreadable VPN app with {@link #lookupActiveVpn}.
     */
    public static boolean shouldBlockExecution(@NonNull Context context) {
        if (!isKillSwitchEnabled(context)) return false;
        VpnLookup lookup = readActiveVpn(context);
        return lookup.status != VpnLookup.FOUND || !isTrustedVpnPackage(context, lookup.vpnPackage);
    }



    /*
     * Which app provides the current VPN.
     *
     * NetworkCapabilities#getOwnerUid() and the VpnTransportInfo session are redacted for other apps
     * (ConnectivityService clears the owner uid for every caller but the VPN app itself), but
     * ConnectivityService sets the legacy NetworkInfo extra info of a VPN network to
     * "VPN:<package of the VPN app>" (Vpn#agentConnect: NetworkAgentConfig.setLegacyExtraInfo), which
     * the VPN app can't change and which is not redacted. The app of a VPN network never changes:
     * switching the VPN app disconnects the old network first.
     *
     * While the app's uid is blocked (a freezer firewall chain, data saver, ...),
     * ConnectivityService#filterNetworkInfo returns the NetworkInfo as BLOCKED with the extra info
     * cleared, so the VPN app can't be read then. Nothing can leak while blocked; callers that need
     * the answer wait for the block to end (an event, not polling) up to a timeout, then fail.
     */

    /** Result of looking up the VPN of the app's default network. */
    public static final class VpnLookup {
        /** The default network is not a VPN. */
        public static final int NO_VPN = 0;
        /** A VPN; {@link #vpnPackage} is its app, "" if it has no app (unknown origin). */
        public static final int FOUND = 1;
        /** A VPN whose app can't be read right now (the uid is blocked), even after waiting. */
        public static final int UNREADABLE = 2;

        public final int status;
        @Nullable public final String vpnPackage;

        VpnLookup(int status, @Nullable String vpnPackage) {
            this.status = status;
            this.vpnPackage = vpnPackage;
        }
    }

    public interface VpnLookupCallback {
        /** Called on the main thread. */
        void onVpnLookup(@NonNull VpnLookup lookup);
    }

    /** How long interactive lookups wait for an unreadable VPN app before failing. */
    public static final long VPN_LOOKUP_TIMEOUT_MS = 3000;

    /** Read the VPN of the app's default network once, without waiting. */
    @NonNull
    public static VpnLookup readActiveVpn(@NonNull Context context) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return new VpnLookup(VpnLookup.NO_VPN, null);
        Network network = cm.getActiveNetwork();
        if (network == null) return new VpnLookup(VpnLookup.NO_VPN, null);
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
            return new VpnLookup(VpnLookup.NO_VPN, null);
        return readVpn(cm, network);
    }

    @SuppressWarnings("deprecation")
    private static VpnLookup readVpn(ConnectivityManager cm, Network network) {
        NetworkInfo info = cm.getNetworkInfo(network);
        String extra = info == null ? null : info.getExtraInfo();
        if (extra != null && extra.startsWith(VPN_EXTRA_INFO_PREFIX))
            return new VpnLookup(VpnLookup.FOUND, extra.substring(VPN_EXTRA_INFO_PREFIX.length()));
        if (info != null && info.getDetailedState() == NetworkInfo.DetailedState.BLOCKED)
            return new VpnLookup(VpnLookup.UNREADABLE, null);
        return new VpnLookup(VpnLookup.FOUND, "");
    }

    /**
     * Look up the VPN of the app's default network. If its app can't be read because the uid is
     * blocked, wait (for a blocked status / default network callback, no polling) until it can, up
     * to timeoutMs, then report {@link VpnLookup#UNREADABLE}. callback runs once, on the main thread.
     */
    public static void lookupActiveVpn(@NonNull Context context, long timeoutMs, @NonNull VpnLookupCallback callback) {
        final Context appContext = context.getApplicationContext();
        VpnLookup first = readActiveVpn(appContext);
        if (first.status != VpnLookup.UNREADABLE) {
            sMainHandler.post(() -> callback.onVpnLookup(first));
            return;
        }

        ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        final boolean[] done = {false};
        final ConnectivityManager.NetworkCallback[] holder = new ConnectivityManager.NetworkCallback[1];
        final Runnable[] finish = new Runnable[1];

        Runnable recheck = () -> {
            if (done[0]) return;
            VpnLookup lookup = readActiveVpn(appContext);
            if (lookup.status == VpnLookup.UNREADABLE) return;
            done[0] = true;
            finish[0].run();
            callback.onVpnLookup(lookup);
        };
        Runnable timeout = () -> {
            if (done[0]) return;
            done[0] = true;
            finish[0].run();
            Logger.logInfo(LOG_TAG, "VPN app still unreadable after " + timeoutMs + " ms");
            callback.onVpnLookup(new VpnLookup(VpnLookup.UNREADABLE, null));
        };
        finish[0] = () -> {
            sMainHandler.removeCallbacks(timeout);
            try {
                cm.unregisterNetworkCallback(holder[0]);
            } catch (RuntimeException ignored) {
            }
        };
        holder[0] = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onBlockedStatusChanged(@NonNull Network network, boolean blocked) {
                if (!blocked) sMainHandler.post(recheck);
            }

            @Override
            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities caps) {
                sMainHandler.post(recheck);
            }

            @Override
            public void onLost(@NonNull Network network) {
                sMainHandler.post(recheck);
            }
        };

        Logger.logInfo(LOG_TAG, "VPN app unreadable (uid blocked), waiting up to " + timeoutMs + " ms");
        sMainHandler.postDelayed(timeout, timeoutMs);
        try {
            cm.registerDefaultNetworkCallback(holder[0]);
        } catch (RuntimeException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to wait for the VPN app", e);
            sMainHandler.removeCallbacks(timeout);
            sMainHandler.post(timeout);
        }
    }

    /**
     * Whether a VPN of vpnPackage is trusted by the current setting: only VPNs of listed packages,
     * never a VPN of unknown origin, and none at all while the list is empty.
     */
    public static boolean isTrustedVpnPackage(@NonNull Context context, @Nullable String vpnPackage) {
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context);
        return isTrustedVpnPackage(preferences == null ? null : preferences.getTrustedVpnPackages(), vpnPackage);
    }

    /** Same as {@link #isTrustedVpnPackage(Context, String)} for a given trusted list. */
    public static boolean isTrustedVpnPackage(@Nullable Set<String> trusted, @Nullable String vpnPackage) {
        if (vpnPackage == null) return false;
        if (trusted == null || vpnPackage.isEmpty()) return false;
        return trusted.contains(vpnPackage);
    }

    /**
     * Incremented (on the kill switch thread) for every default network change, right before the
     * kill. Closes the gap between checking the network and actually starting a process: a change
     * in between would otherwise kill nothing (the process doesn't exist yet) and let it run on the
     * new network. See {@link #networkGeneration()} and {@link #killIfNetworkChangedSince(long)}.
     */
    private static volatile long sNetworkGeneration;

    /** Read before checking the network for starting a process. */
    public static long networkGeneration() {
        return sNetworkGeneration;
    }

    /**
     * Call right after starting a process that was allowed by a check made after reading
     * generation: if the default network changed in between, kill all processes now (on the
     * calling thread), since the kill for that change may have run before the process existed.
     * A change after this call is handled by the regular kill.
     */
    public static void killIfNetworkChangedSince(long generation) {
        if (sNetworkGeneration == generation) return;
        VpnKillSwitch killSwitch = sInstance;
        if (killSwitch != null) killSwitch.killAll("default network changed while starting a process", true);
    }

    /**
     * Kill all app processes now, e.g. after the VPN in use was removed from the trusted list.
     * Runs on the kill switch thread.
     */
    public static void killAllProcesses(@NonNull String reason) {
        VpnKillSwitch killSwitch = sInstance;
        if (killSwitch == null) return;
        killSwitch.mHandler.post(() -> killSwitch.killAll(reason, true));
    }



    /*
     * Kill on default network changes.
     *
     * Any change of the default network kills, before and without any lookup: the decision needs
     * nothing but the Network the callback carries, so it works the same right after being frozen
     * or while the uid is blocked. Switching from one trusted VPN to another (or a VPN app
     * re-creating its network) therefore also kills, which is accepted. Only capability updates of
     * the same network (e.g. the VPN's underlying network changing) don't. Whether a new VPN is
     * trusted only matters for starting processes, which is checked then.
     */

    private void register() {
        // Deliver callbacks on a dedicated thread, so a busy main thread can not delay the kill.
        HandlerThread thread = new HandlerThread("VpnKillSwitch");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        mHandler = handler;

        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                onDefaultNetwork(network);
            }

            @Override
            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities caps) {
                onDefaultNetwork(network);
            }

            @Override
            public void onLost(@NonNull Network network) {
                if (!network.equals(mCurrentDefault)) return;
                mCurrentDefault = null;
                sNetworkGeneration++;
                killAll("default network lost", true);
            }
        };

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mConnectivityManager.registerDefaultNetworkCallback(callback, handler);
        } else {
            // No Handler overload before API 26: re-post onto our thread to keep state single threaded.
            mConnectivityManager.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    handler.post(() -> callback.onAvailable(network));
                }

                @Override
                public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities caps) {
                    handler.post(() -> callback.onCapabilitiesChanged(network, caps));
                }

                @Override
                public void onLost(@NonNull Network network) {
                    handler.post(() -> callback.onLost(network));
                }
            });
        }
        Logger.logDebug(LOG_TAG, "Registered default network callback");
    }

    private void onDefaultNetwork(Network network) {
        if (network.equals(mCurrentDefault)) return;
        // No previous default: this is the second half of a loss that already killed and notified
        // (onLost is followed by onAvailable of the new default), or the first callback after
        // start. Kill again anyway, but count it as the same change for the notices.
        boolean notify = mCurrentDefault != null;
        mCurrentDefault = network;
        sNetworkGeneration++;
        killAll("default network changed", notify);
    }

    /**
     * Kill all other processes of the app uid. notify: show the toast and, without the kernel
     * "require VPN" lock, the possible-leak warning. Whether anything was actually killed can't be
     * told (see below), so callers pass false for the second kill of one network change.
     */
    private synchronized void killAll(String reason, boolean notify) {
        if (!isKillSwitchEnabled(mContext)) {
            Logger.logInfo(LOG_TAG, reason + ", kill switch is turned off");
            return;
        }

        // kill(-1, sig) signals every process the caller is allowed to signal, except init and the
        // caller itself: for an app, exactly the other processes of its own uid. Its result can't
        // tell whether anything was killed: it counts the processes of other uids it isn't allowed
        // to signal too, so it succeeds (never ESRCH) whenever any process exists.
        try {
            Os.kill(-1, OsConstants.SIGKILL);
        } catch (ErrnoException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "kill(-1, SIGKILL) failed", e);
        }

        Logger.logInfo(LOG_TAG, reason + ", killed all app processes");
        if (!notify) return;

        // Dialogs in TermuxActivity like the other warnings (kept until the user comes back if it
        // isn't visible; the app never brings itself to the foreground): always the kill, plus,
        // without the kernel "require VPN" lock, that traffic could have left directly in the window
        // between the change and the kill above.
        raiseWarning(WARNING_PROCESSES_KILLED);
        Boolean forced = ForcedVpnMonitor.queryForced(Process.myUid());
        if (Boolean.FALSE.equals(forced)) {
            Logger.logInfo(LOG_TAG, "Forced VPN was not enabled when the processes were killed");
            raiseWarning(WARNING_LEAK_AFTER_DISCONNECT);
        } else if (forced == null) {
            Logger.logInfo(LOG_TAG, "Forced VPN state couldn't be read when the processes were killed");
            raiseWarning(WARNING_LEAK_UNVERIFIED);
        }
    }

}
