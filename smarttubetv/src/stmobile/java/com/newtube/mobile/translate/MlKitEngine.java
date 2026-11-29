package com.newtube.mobile.translate;

import android.content.Context;
import android.util.Log;

import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * NEWTUBE(translate): Google ML Kit on-device translator.
 *
 * Stands in for the bundled engine that used to live in the original fork's
 * {@code libtranslate_jni.so}. It is the fallback whenever the heavier engine is missing,
 * still downloading, or has crashed.
 *
 * Threading: {@code Translator.translate} posts its work to ML Kit's own executor, so calls
 * from the cue thread are cheap. Callbacks are delivered on the main thread (ML Kit's
 * default), which is where the subtitle view lives.
 */
public final class MlKitEngine implements TranslationEngine {
    private static final String TAG = "SubtitleTranslate";

    private final Context mContext;
    private final Map<String, Translator> mTranslators = new HashMap<>();
    private final Map<String, Boolean> mWarm = new HashMap<>();
    private volatile boolean mReleased;

    public MlKitEngine(Context context) {
        mContext = context.getApplicationContext();
    }

    @Override
    public boolean supports(String sourceLangCode) {
        return mlKitCode(sourceLangCode) != null;
    }

    @Override
    public String name() {
        return "ML Kit";
    }

    @Override
    public void warmUp(final String sourceLangCode) {
        final String code = mlKitCode(sourceLangCode);
        if (code == null || mReleased) {
            return;
        }

        try {
            Translator translator = translatorFor(code);
            if (translator == null) {
                return;
            }
            translator.downloadModelIfNeeded(new DownloadConditions.Builder().build())
                    .addOnSuccessListener(unused -> mWarm.put(code, true))
                    .addOnFailureListener(e -> Log.w(TAG, "mlkit model unavailable for " + code, e));
        } catch (Throwable e) {
            Log.w(TAG, "mlkit warmUp failed", e);
        }
    }

    @Override
    public void translate(final String sourceLangCode, final String text, final Callback callback) {
        final String code = mlKitCode(sourceLangCode);
        if (code == null) {
            callback.onFailure(new IllegalArgumentException("unsupported language: " + sourceLangCode));
            return;
        }
        if (mReleased) {
            callback.onFailure(new IllegalStateException("engine released"));
            return;
        }

        try {
            final Translator translator = translatorFor(code);
            if (translator == null) {
                callback.onFailure(new IllegalStateException("no translator for " + code));
                return;
            }

            translator.translate(text)
                    .addOnSuccessListener(callback::onSuccess)
                    .addOnFailureListener(error -> {
                        // The model may simply not be downloaded yet (first run, no Wi-Fi).
                        if (mWarm.put(code, true) == null) {
                            downloadThenRetry(translator, text, callback);
                        } else {
                            callback.onFailure(error);
                        }
                    });
        } catch (Throwable e) {
            callback.onFailure(e);
        }
    }

    private void downloadThenRetry(final Translator translator, final String text,
                                   final Callback callback) {
        try {
            translator.downloadModelIfNeeded(new DownloadConditions.Builder().build())
                    .addOnSuccessListener(unused -> translator.translate(text)
                            .addOnSuccessListener(callback::onSuccess)
                            .addOnFailureListener(callback::onFailure))
                    .addOnFailureListener(callback::onFailure);
        } catch (Throwable e) {
            callback.onFailure(e);
        }
    }

    private Translator translatorFor(String mlKitCode) {
        synchronized (mTranslators) {
            Translator existing = mTranslators.get(mlKitCode);
            if (existing != null) {
                return existing;
            }
            try {
                TranslatorOptions options = new TranslatorOptions.Builder()
                        .setSourceLanguage(mlKitCode)
                        .setTargetLanguage(TranslateLanguage.CHINESE)
                        .build();
                Translator translator = Translation.getClient(options);
                mTranslators.put(mlKitCode, translator);
                return translator;
            } catch (Throwable e) {
                Log.w(TAG, "mlkit translator create failed for " + mlKitCode, e);
                return null;
            }
        }
    }

    @Override
    public void release() {
        mReleased = true;
        synchronized (mTranslators) {
            for (Translator translator : mTranslators.values()) {
                try {
                    translator.close();
                } catch (Throwable ignored) {
                }
            }
            mTranslators.clear();
            mWarm.clear();
        }
    }

    /** Maps our (BCP-47-ish) track language to an ML Kit language code, or null. */
    public static String mlKitCode(String sourceLangCode) {
        if (sourceLangCode == null) {
            return null;
        }

        String lang = sourceLangCode.trim().toLowerCase();
        int dash = lang.indexOf('-');
        if (dash > 0) {
            lang = lang.substring(0, dash);
        }
        int underscore = lang.indexOf('_');
        if (underscore > 0) {
            lang = lang.substring(0, underscore);
        }

        if (lang.isEmpty() || "zh".equals(lang)) {
            return null; // already Chinese, or unknown: nothing to do
        }

        try {
            java.util.List<String> codes = TranslateLanguage.getAllLanguages();
            if (codes.contains(lang)) {
                return lang;
            }
        } catch (Throwable ignored) {
        }

        String mapped = mapLegacy(lang);
        return mapped;
    }

    /** A few track tags YouTube still ships in their legacy three letter form. */
    private static String mapLegacy(String lang) {
        switch (lang) {
            case "eng": return TranslateLanguage.ENGLISH;
            case "jpn": return TranslateLanguage.JAPANESE;
            case "kor": return TranslateLanguage.KOREAN;
            case "spa": return TranslateLanguage.SPANISH;
            case "fra": case "fre": return TranslateLanguage.FRENCH;
            case "deu": case "ger": return TranslateLanguage.GERMAN;
            case "ita": return TranslateLanguage.ITALIAN;
            case "rus": return TranslateLanguage.RUSSIAN;
            case "por": return TranslateLanguage.PORTUGUESE;
            case "vie": return TranslateLanguage.VIETNAMESE;
            case "tha": return TranslateLanguage.THAI;
            case "tur": return TranslateLanguage.TURKISH;
            case "ara": return TranslateLanguage.ARABIC;
            case "hin": return TranslateLanguage.HINDI;
            case "ind": return TranslateLanguage.INDONESIAN;
            default: return null;
        }
    }
}
