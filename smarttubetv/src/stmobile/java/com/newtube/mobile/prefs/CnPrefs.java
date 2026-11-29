package com.newtube.mobile.prefs;

import android.content.Context;

/**
 * NEWTUBE(cn): the handful of switches this fork adds on top of upstream. They live in their
 * own preferences file so an upstream PlayerData change can never clobber them.
 */
public final class CnPrefs {
    private static final String PREFS = "cn_prefs";
    private static final String KEY_EXIT_STOP = "exit_stop_playback";
    private static final String KEY_LANG_FILTER = "caption_lang_filter";

    private CnPrefs() {
    }

    /** Leaving the app pauses playback instead of continuing in the background. */
    public static boolean exitStopPlayback(Context context) {
        return prefs(context).getBoolean(KEY_EXIT_STOP, true);
    }

    public static void setExitStopPlayback(Context context, boolean value) {
        prefs(context).edit().putBoolean(KEY_EXIT_STOP, value).apply();
    }

    /** Hides the long tail of subtitle tracks, keeping the languages people actually use. */
    public static boolean captionLangFilter(Context context) {
        return prefs(context).getBoolean(KEY_LANG_FILTER, true);
    }

    public static void setCaptionLangFilter(Context context, boolean value) {
        prefs(context).edit().putBoolean(KEY_LANG_FILTER, value).apply();
    }

    /** Languages the filter keeps (plus auto-generated and the current selection). */
    public static boolean isKeptLanguage(String language) {
        if (language == null) {
            return false;
        }
        String lang = language.toLowerCase();
        if (lang.startsWith("zh")) {
            return true; // never hide the language being read
        }
        switch (lang.length() > 2 ? lang.substring(0, 2) : lang) {
            case "en":
            case "ja":
            case "ko":
            case "fr":
            case "de":
            case "es":
            case "it":
            case "pt":
            case "ru":
                return true;
            default:
                return false;
        }
    }

    private static android.content.SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
