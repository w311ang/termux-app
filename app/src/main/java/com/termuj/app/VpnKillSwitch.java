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
 * the terminal, and plugins sharing the uid) as soon as the app's default network stops going
 * through a VPN, so that they can not keep talking to the outside network directly.
 *
 * The kill is triggered by a VPN -> non-VPN transition (or loss of the VPN network). In addition,
 * while the setting is enabled and no VPN is active, {@link #shouldBlockExecution(Context)} makes
 * {@link TermuxService} refuse to start any new session or command, so with no VPN at app start
 * not even the shell is started.
 *
 * "VPN" here always means a VPN of a trusted VPN app ({@link TermuxAppSharedPreferences#getTrustedVpnPackages()},
 * any VPN app while the list is empty): an untrusted VPN is handled exactly like no VPN, and switching
 * from a trusted to an untrusted VPN counts as the VPN disconnecting.
 *
 * The {@link TermuxAppSharedPreferences#shouldKillProcessesOnVpnDisconnect()} setting is read at
 * the moment of the transition, so toggling it takes effect immediately.
 *
 * This is a reactive measure: there is a short window (normally milliseconds) between the VPN
 * going away and the processes being killed. For a leak-proof setup also enable the system's
 * "Block connections without VPN" (lockdown) option.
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
    private boolean mCurrentDefaultIsTrustedVpn;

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
        void showVpnWarning(int titleResId, int messageResId);
    }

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

    /** Called on the main thread when TermuxActivity becomes visible ({@code presenter}) or hidden ({@code null}). */
    public static void setWarningPresenter(WarningPresenter presenter) {
        sWarningPresenter = presenter;
        if (presenter == null) return;
        for (int warning : sPendingWarnings)
            showWarning(presenter, warning);
        sPendingWarnings.clear();
    }

    /**
     * Whether to ask the user before starting the first shell: the kill switch is enabled, a VPN is
     * active, but the kernel "require VPN" lock is not enabled for the app, and the user hasn't
     * already chosen to start anyway.
     */
    public static boolean shouldWarnForcedVpnMissing(@NonNull Context context) {
        if (sForcedVpnMissingAcknowledged || !isKillSwitchEnabled(context)) return false;
        return Boolean.FALSE.equals(ForcedVpnMonitor.queryForced(Process.myUid()));
    }

    public static void acknowledgeForcedVpnMissing() {
        sForcedVpnMissingAcknowledged = true;
    }

    private static void onForcedVpnStateChanged(Context context, Boolean forced) {
        Boolean previous = sForcedVpn;
        sForcedVpn = forced;
        if (Boolean.TRUE.equals(previous) && Boolean.FALSE.equals(forced) && isKillSwitchEnabled(context)) {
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
            presenter.showVpnWarning(R.string.title_forced_vpn_removed, R.string.msg_forced_vpn_removed);
        else if (warning == WARNING_LEAK_AFTER_DISCONNECT)
            presenter.showVpnWarning(R.string.title_vpn_leak_possible, R.string.msg_vpn_leak_possible);
    }

    private static boolean isKillSwitchEnabled(Context context) {
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context);
        return preferences != null && preferences.shouldKillProcessesOnVpnDisconnect();
    }

    /**
     * Whether starting a new process (terminal session, background task, plugin command) must be
     * refused: the kill switch is enabled and the app's default network does not go through a VPN
     * of a trusted VPN app.
     */
    public static boolean shouldBlockExecution(@NonNull Context context) {
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context);
        if (preferences == null || !preferences.shouldKillProcessesOnVpnDisconnect()) return false;
        return !isTrustedVpnActive(context);
    }

    /** Whether the default network of the app's uid currently goes through a VPN (trusted or not). */
    public static boolean isVpnActive(@NonNull Context context) {
        return getActiveVpnPackage(context) != null;
    }

    /** Whether the default network of the app's uid currently goes through a VPN of a trusted app. */
    public static boolean isTrustedVpnActive(@NonNull Context context) {
        return isTrustedVpnPackage(context, getActiveVpnPackage(context));
    }

    /**
     * Package of the VPN app providing the app's default network, "" if it's a VPN of unknown
     * origin, or {@code null} if the default network is not a VPN.
     */
    @Nullable
    public static String getActiveVpnPackage(@NonNull Context context) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return null;
        return getVpnPackage(cm, cm.getActiveNetwork());
    }

    /**
     * Package of the VPN app providing network ("" if unknown), or {@code null} if it's not a VPN.
     *
     * NetworkCapabilities#getOwnerUid() and the VpnTransportInfo session are redacted for other apps,
     * but ConnectivityService sets the legacy NetworkInfo extra info of a VPN network to
     * "VPN:<package of the VPN app>" itself (the VPN app can't change it), and it is not redacted.
     */
    @Nullable
    private static String getVpnPackage(ConnectivityManager cm, @Nullable Network network) {
        if (network == null) return null;
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null;
        String vpnPackage = readVpnPackage(cm, network);
        return VPN_PACKAGE_BLOCKED.equals(vpnPackage) ? "" : vpnPackage;
    }

    /**
     * Package of the VPN app of a network already known to be a VPN, "" if unavailable. One binder
     * call. The VPN app is fixed when the VPN network is created (Vpn#agentConnect:
     * {@code NetworkAgentConfig.setLegacyExtraInfo("VPN:" + mPackage)}), and switching the VPN app
     * disconnects the old network first.
     *
     * While the app's uid is blocked (e.g. a freezer firewall chain, data saver),
     * ConnectivityService#filterNetworkInfo returns the NetworkInfo as BLOCKED with the extra info
     * cleared: {@link #VPN_PACKAGE_BLOCKED} is returned then.
     */
    @SuppressWarnings("deprecation")
    private static String readVpnPackage(ConnectivityManager cm, Network network) {
        NetworkInfo info = cm.getNetworkInfo(network);
        String extra = info == null ? null : info.getExtraInfo();
        if (extra != null && extra.startsWith(VPN_EXTRA_INFO_PREFIX))
            return extra.substring(VPN_EXTRA_INFO_PREFIX.length());
        if (info != null && info.getDetailedState() == NetworkInfo.DetailedState.BLOCKED)
            return VPN_PACKAGE_BLOCKED;
        return "";
    }

    /** Returned by {@link #readVpnPackage} while the app's uid is blocked; never a real package. */
    private static final String VPN_PACKAGE_BLOCKED = "\0blocked";

    /**
     * Whether a VPN of vpnPackage (see {@link #getVpnPackage}) is trusted: any VPN while the trusted
     * list is empty, otherwise only VPNs of listed packages (never a VPN of unknown origin).
     */
    private static boolean isTrustedVpnPackage(Context context, @Nullable String vpnPackage) {
        if (vpnPackage == null) return false;
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context);
        Set<String> trusted = preferences == null ? null : preferences.getTrustedVpnPackages();
        if (trusted == null || trusted.isEmpty()) return true;
        return !vpnPackage.isEmpty() && trusted.contains(vpnPackage);
    }

    /**
     * Called after the trusted VPN apps setting changed: re-evaluate the current default network,
     * so dropping the trust of the VPN in use is handled like that VPN disconnecting.
     */
    public static void onTrustedVpnPackagesChanged() {
        VpnKillSwitch killSwitch = sInstance;
        if (killSwitch == null) return;
        killSwitch.mHandler.post(() -> {
            if (killSwitch.mCurrentDefault == null) return;
            boolean wasTrustedVpn = killSwitch.mCurrentDefaultIsTrustedVpn;
            killSwitch.mCurrentDefaultIsTrustedVpn = false;
            killSwitch.verifyCurrentDefault(killSwitch.mConnectivityManager.getNetworkCapabilities(killSwitch.mCurrentDefault));
            if (wasTrustedVpn && !killSwitch.mCurrentDefaultIsTrustedVpn)
                killSwitch.killAll("the VPN in use is no longer trusted");
        });
    }

    private void register() {
        // Deliver callbacks on a dedicated thread, so a busy main thread can not delay the kill.
        HandlerThread thread = new HandlerThread("VpnKillSwitch");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        mHandler = handler;

        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                // Before API 26 onCapabilitiesChanged() is not guaranteed to follow, so query them.
                onDefaultNetworkCapabilities(network, mConnectivityManager.getNetworkCapabilities(network));
            }

            @Override
            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities caps) {
                onDefaultNetworkCapabilities(network, caps);
            }

            @Override
            public void onBlockedStatusChanged(@NonNull Network network, boolean blocked) {
                // Verification that was impossible while blocked (VPN app unreadable) is done now.
                if (!blocked && network.equals(mCurrentDefault) && !mCurrentDefaultIsTrustedVpn)
                    verifyCurrentDefault(mConnectivityManager.getNetworkCapabilities(network));
            }

            @Override
            public void onLost(@NonNull Network network) {
                if (!network.equals(mCurrentDefault)) return;
                mCurrentDefault = null;
                mCurrentDefaultIsTrustedVpn = false;
                killAll("default network lost");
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
                public void onBlockedStatusChanged(@NonNull Network network, boolean blocked) {
                    handler.post(() -> callback.onBlockedStatusChanged(network, blocked));
                }

                @Override
                public void onLost(@NonNull Network network) {
                    handler.post(() -> callback.onLost(network));
                }
            });
        }
        Logger.logDebug(LOG_TAG, "Registered default network callback");
    }

    /**
     * Any change of the default network kills, before and without any lookup: the decision needs
     * nothing but the Network the callback carries, so it works the same right after being frozen
     * or while the uid is blocked. Switching from one trusted VPN to another (or a VPN app
     * re-creating its network) therefore also kills, which is accepted. Only capability updates of
     * the same network (e.g. the VPN's underlying network changing) don't.
     *
     * Whether the new default is a trusted VPN is looked up only afterwards, see
     * {@link #verifyCurrentDefault}; starting new processes is checked separately with a fresh
     * lookup ({@link #shouldBlockExecution}).
     */
    private void onDefaultNetworkCapabilities(Network network, NetworkCapabilities caps) {
        if (!network.equals(mCurrentDefault)) {
            mCurrentDefault = network;
            mCurrentDefaultIsTrustedVpn = false;
            killAll("default network changed");
        }
        if (!mCurrentDefaultIsTrustedVpn) verifyCurrentDefault(caps);
    }

    /**
     * Record whether the current default network is a VPN of a trusted app, after any kill. While
     * the uid is blocked the VPN app can't be read; onBlockedStatusChanged() retries once unblocked.
     */
    private void verifyCurrentDefault(NetworkCapabilities caps) {
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || mCurrentDefault == null) return;
        String vpnPackage = readVpnPackage(mConnectivityManager, mCurrentDefault);
        if (VPN_PACKAGE_BLOCKED.equals(vpnPackage)) {
            Logger.logInfo(LOG_TAG, "Default VPN app unreadable while blocked, verifying once unblocked");
            return;
        }
        mCurrentDefaultIsTrustedVpn = isTrustedVpnPackage(mContext, vpnPackage);
        Logger.logInfo(LOG_TAG, "Default network is a " + (mCurrentDefaultIsTrustedVpn ? "trusted" : "untrusted")
            + " VPN of \"" + vpnPackage + "\"");
    }

    private void killAll(String reason) {
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(mContext);
        if (preferences == null || !preferences.shouldKillProcessesOnVpnDisconnect()) {
            Logger.logInfo(LOG_TAG, reason + ", kill switch is turned off");
            return;
        }

        // kill(-1, sig) signals every process the caller is allowed to signal, except init and the
        // caller itself. For an app that is exactly the other processes of its own uid.
        try {
            Os.kill(-1, OsConstants.SIGKILL);
        } catch (ErrnoException e) {
            // ESRCH: there was no other process, e.g. none could start without a trusted VPN.
            if (e.errno == OsConstants.ESRCH) {
                Logger.logDebug(LOG_TAG, reason + ", no process to kill");
                return;
            }
            Logger.logStackTraceWithMessage(LOG_TAG, "kill(-1, SIGKILL) failed", e);
        }

        Logger.logInfo(LOG_TAG, reason + ", killed all app processes");
        Logger.showToast(mContext, mContext.getString(R.string.msg_vpn_kill_switch_triggered), true);

        // Without the kernel "require VPN" lock, traffic could have left directly in the window
        // between the VPN going down and the kill above.
        Boolean forced = ForcedVpnMonitor.queryForced(Process.myUid());
        if (Boolean.FALSE.equals(forced)) {
            Logger.logInfo(LOG_TAG, "Forced VPN was not enabled when the VPN disconnected");
            raiseWarning(WARNING_LEAK_AFTER_DISCONNECT);
        }
    }

}
