package com.termuj.app.fragments.settings;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.VpnService;
import android.os.Bundle;
import android.text.TextUtils;

import android.app.AlertDialog;

import androidx.annotation.Keep;
import androidx.preference.MultiSelectListPreference;
import androidx.preference.PreferenceDataStore;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceManager;

import com.termuj.R;
import com.termuj.app.VpnKillSwitch;
import com.termuj.shared.settings.preferences.TermuxAppSharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

@Keep
public class TermuxPreferencesFragment extends PreferenceFragmentCompat {

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) return;

        PreferenceManager preferenceManager = getPreferenceManager();
        preferenceManager.setPreferenceDataStore(TermuxPreferencesDataStore.getInstance(context));

        setPreferencesFromResource(R.xml.termux_preferences, rootKey);

        setupTrustedVpnPackages(context);
    }

    /** Offer every installed VPN app, plus trusted packages that are no longer installed. */
    private void setupTrustedVpnPackages(Context context) {
        MultiSelectListPreference preference = findPreference("trusted_vpn_packages");
        if (preference == null) return;

        PackageManager pm = context.getPackageManager();
        Map<String, String> labels = new TreeMap<>();
        for (ResolveInfo info : pm.queryIntentServices(new Intent(VpnService.SERVICE_INTERFACE), 0)) {
            if (info.serviceInfo == null) continue;
            if (!Manifest.permission.BIND_VPN_SERVICE.equals(info.serviceInfo.permission)) continue;
            String packageName = info.serviceInfo.packageName;
            if (!labels.containsKey(packageName))
                labels.put(packageName, info.serviceInfo.applicationInfo.loadLabel(pm) + "\n" + packageName);
        }

        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context, true);
        if (preferences != null) {
            for (String packageName : preferences.getTrustedVpnPackages())
                if (!labels.containsKey(packageName))
                    labels.put(packageName, packageName + "\n" + context.getString(R.string.termux_trusted_vpn_packages_not_installed));
        }

        // Sort by label for display
        List<Map.Entry<String, String>> entries = new ArrayList<>(labels.entrySet());
        Collections.sort(entries, (a, b) -> a.getValue().compareToIgnoreCase(b.getValue()));
        CharSequence[] names = new CharSequence[entries.size()];
        CharSequence[] values = new CharSequence[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            names[i] = entries.get(i).getValue();
            values[i] = entries.get(i).getKey();
        }
        preference.setEntries(names);
        preference.setEntryValues(values);

        preference.setSummaryProvider(p -> {
            Set<String> selected = ((MultiSelectListPreference) p).getValues();
            if (selected == null || selected.isEmpty())
                return context.getString(R.string.termux_trusted_vpn_packages_summary_any);
            List<String> shown = new ArrayList<>();
            for (Map.Entry<String, String> entry : entries)
                if (selected.contains(entry.getKey())) shown.add(entry.getValue().split("\n", 2)[0]);
            return context.getString(R.string.termux_trusted_vpn_packages_summary_selected, TextUtils.join(", ", shown));
        });

        // Check the new list against the VPN in use before saving it.
        preference.setOnPreferenceChangeListener((p, newValue) -> {
            @SuppressWarnings("unchecked")
            Set<String> newTrusted = new HashSet<>((Set<String>) newValue);
            onTrustedVpnPackagesChange((MultiSelectListPreference) p, newTrusted);
            return false; // saved below once checked
        });
    }

    /**
     * Save a new trusted VPN apps list only once the app of the VPN in use is known: if it can't be
     * read (the uid is blocked) even after waiting, the change is refused. If the VPN in use is not
     * trusted by the new list, all processes are killed, like for a disconnect.
     */
    private void onTrustedVpnPackagesChange(MultiSelectListPreference preference, Set<String> newTrusted) {
        Context context = getContext();
        if (context == null) return;

        AlertDialog checking = null;
        if (VpnKillSwitch.readActiveVpn(context).status == VpnKillSwitch.VpnLookup.UNREADABLE) {
            checking = new AlertDialog.Builder(context).setMessage(R.string.msg_checking_vpn).setCancelable(false).show();
        }
        final AlertDialog checkingDialog = checking;

        VpnKillSwitch.lookupActiveVpn(context, VpnKillSwitch.VPN_LOOKUP_TIMEOUT_MS, lookup -> {
            if (checkingDialog != null) checkingDialog.dismiss();
            if (!isAdded()) return;

            if (lookup.status == VpnKillSwitch.VpnLookup.UNREADABLE) {
                new AlertDialog.Builder(context)
                    .setTitle(R.string.title_trusted_vpn_change_failed)
                    .setMessage(R.string.msg_trusted_vpn_change_failed)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
                return;
            }

            preference.setValues(newTrusted); // persists through the data store, updates the summary

            if (lookup.status == VpnKillSwitch.VpnLookup.FOUND && !VpnKillSwitch.isTrustedVpnPackage(newTrusted, lookup.vpnPackage))
                VpnKillSwitch.killAllProcesses("the VPN in use is no longer trusted");
        });
    }

}

class TermuxPreferencesDataStore extends PreferenceDataStore {

    private final Context mContext;
    private final TermuxAppSharedPreferences mPreferences;

    private static TermuxPreferencesDataStore mInstance;

    private TermuxPreferencesDataStore(Context context) {
        mContext = context;
        mPreferences = TermuxAppSharedPreferences.build(context, true);
    }

    public static synchronized TermuxPreferencesDataStore getInstance(Context context) {
        if (mInstance == null) {
            mInstance = new TermuxPreferencesDataStore(context);
        }
        return mInstance;
    }



    @Override
    public void putStringSet(String key, Set<String> values) {
        if (mPreferences == null || key == null) return;
        if ("trusted_vpn_packages".equals(key)) {
            mPreferences.setTrustedVpnPackages(values);
        }
    }

    @Override
    public Set<String> getStringSet(String key, Set<String> defValues) {
        if (mPreferences == null || key == null) return defValues;
        if ("trusted_vpn_packages".equals(key)) return mPreferences.getTrustedVpnPackages();
        return defValues;
    }



    @Override
    public void putBoolean(String key, boolean value) {
        if (mPreferences == null) return;
        if (key == null) return;

        switch (key) {
            case "kill_processes_on_vpn_disconnect":
                mPreferences.setKillProcessesOnVpnDisconnect(value);
                VpnKillSwitch.onKillSwitchSettingChanged(value);
                break;
            default:
                break;
        }
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        if (mPreferences == null) return defValue;
        if (key == null) return defValue;

        switch (key) {
            case "kill_processes_on_vpn_disconnect":
                return mPreferences.shouldKillProcessesOnVpnDisconnect();
            default:
                return defValue;
        }
    }

}
