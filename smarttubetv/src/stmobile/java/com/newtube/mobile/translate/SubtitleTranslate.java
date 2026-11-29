package com.newtube.mobile.translate;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;

import androidx.media3.common.text.Cue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * NEWTUBE(translate): turns media3 cues into Simplified Chinese cues on the fly.
 *
 * <p>Design rules, learned from the API-era build that this replaces:
 * <ul>
 *   <li>Nothing here blocks the cue thread. A cue that is not cached yet is shown in its
 *       original language and replaced as soon as the engine answers (typically &lt;100 ms,
 *       so the swap is not visible).</li>
 *   <li>Every entry point is wrapped in {@code catch (Throwable)}: a broken translator must
 *       degrade to "no translation", never take the player down. After
 *       {@link #MAX_FAILURES} consecutive failures translation switches itself off and tells
 *       the user once.</li>
 *   <li>Results are cached in memory and on disk, so re-watching costs nothing.</li>
 * </ul>
 */
public final class SubtitleTranslate {
    private static final String TAG = "SubtitleTranslate";
    private static final String PREFS = "subtitle_translate";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_BILINGUAL = "bilingual";
    private static final String KEY_ENGINE_LOCKED_OUT = "mlkit_locked";
    private static final int MAX_FAILURES = 3;
    private static final int MEM_CACHE = 3000;
    private static final int DISK_READ_LIMIT = 4000;

    private static volatile SubtitleTranslate sInstance;

    private final Context mContext;
    private final LruCache<String, String> mCache = new LruCache<>(MEM_CACHE);
    private final Set<String> mInFlight = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> mFailed = Collections.synchronizedSet(new HashSet<>());
    private final StringBuffer mDiskBuffer = new StringBuffer();

    private volatile TranslationEngine mEngine;
    private volatile String mSourceLang;
    private volatile boolean mEnabled;
    private volatile boolean mBilingual;
    private volatile int mConsecutiveFailures;
    private volatile boolean mNotified;
    private volatile Runnable mListener;
    private volatile String mVideoKey;
    private boolean mDiskDirty;

    public interface Notifier {
        void onTranslationUnavailable(String reason);
    }

    private Notifier mNotifier;

    private SubtitleTranslate(Context context) {
        mContext = context.getApplicationContext();
        SharedPreferences prefs = mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        mEnabled = prefs.getBoolean(KEY_ENABLED, false);
        mBilingual = prefs.getBoolean(KEY_BILINGUAL, false);
    }

    public static SubtitleTranslate instance(Context context) {
        SubtitleTranslate local = sInstance;
        if (local == null) {
            synchronized (SubtitleTranslate.class) {
                local = sInstance;
                if (local == null) {
                    local = new SubtitleTranslate(context);
                    sInstance = local;
                }
            }
        }
        return local;
    }

    // ------------------------------------------------------------------ state ----

    public boolean isEnabled() {
        return mEnabled;
    }

    public void setEnabled(boolean enabled) {
        mEnabled = enabled;
        prefs().edit().putBoolean(KEY_ENABLED, enabled).apply();
        if (!enabled) {
            mInFlight.clear();
            notifyListener();
        }
    }

    public boolean isBilingual() {
        return mBilingual;
    }

    public void setBilingual(boolean bilingual) {
        mBilingual = bilingual;
        prefs().edit().putBoolean(KEY_BILINGUAL, bilingual).apply();
        notifyListener();
    }

    public void setNotifier(Notifier notifier) {
        mNotifier = notifier;
    }

    public void setListener(Runnable listener) {
        mListener = listener;
    }

    /** Called when a new video (or subtitle track) becomes active. */
    public void setSource(String videoKey, String langCode) {
        mVideoKey = videoKey;
        if (TextUtils.equals(langCode, mSourceLang)) {
            return;
        }
        mSourceLang = langCode;
        mConsecutiveFailures = 0;
        mNotified = false;
        loadDiskCache(langCode);
    }

    public String engineName() {
        TranslationEngine engine = mEngine;
        return engine != null ? engine.name() : "ML Kit";
    }

    public boolean isActive() {
        return mEnabled && !TextUtils.isEmpty(mSourceLang) && engineSupports(mSourceLang);
    }

    private boolean engineSupports(String lang) {
        try {
            return engine().supports(lang);
        } catch (Throwable e) {
            return false;
        }
    }

    public void warmUp() {
        try {
            if (mEnabled && !TextUtils.isEmpty(mSourceLang)) {
                engine().warmUp(mSourceLang);
            }
        } catch (Throwable e) {
            Log.w(TAG, "warmUp failed", e);
        }
    }

    public void clearCache() {
        mCache.evictAll();
        mFailed.clear();
        mInFlight.clear();
        File dir = cacheDir();
        File[] files = dir != null ? dir.listFiles() : null;
        if (files != null) {
            for (File file : files) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    public int cacheSize() {
        return mCache.size();
    }

    // ------------------------------------------------------------------- cues ----

    /**
     * Rewrites the cues the player is about to display. Cached lines are translated inline;
     * the rest are queued and the listener is fired once they land.
     *
     * @return a new list; the caller's list is left untouched.
     */
    public List<Cue> rewrite(List<Cue> cues) {
        if (cues == null || cues.isEmpty() || !isActive()) {
            return cues;
        }

        try {
            List<Cue> out = new ArrayList<>(cues.size());
            for (Cue cue : cues) {
                if (cue.text == null || cue.text.length() == 0) {
                    out.add(cue);
                    continue;
                }

                String original = cue.text.toString().trim();
                if (original.isEmpty()) {
                    out.add(cue);
                    continue;
                }

                String translated = mCache.get(original);
                if (translated == null) {
                    request(original);
                    out.add(cue); // show the original until the translation lands
                } else {
                    out.add(new Cue.Builder()
                            .setText(compose(translated, original))
                            .build());
                }
            }
            return out;
        } catch (Throwable e) {
            Log.w(TAG, "rewrite failed", e);
            return cues;
        }
    }

    private CharSequence compose(String translated, String original) {
        if (!mBilingual || TextUtils.equals(translated, original)) {
            return translated;
        }
        return translated + "\n" + original;
    }

    private void request(final String original) {
        if (mInFlight.contains(original) || mFailed.contains(original)) {
            return;
        }
        mInFlight.add(original);

        try {
            engine().translate(mSourceLang, original, new TranslationEngine.Callback() {
                @Override
                public void onSuccess(String translated) {
                    mInFlight.remove(original);
                    mConsecutiveFailures = 0;
                    if (translated == null || translated.isEmpty()) {
                        mFailed.add(original);
                        return;
                    }
                    mCache.put(original, translated);
                    appendDisk(original, translated);
                    notifyListener();
                }

                @Override
                public void onFailure(Throwable error) {
                    mInFlight.remove(original);
                    mFailed.add(original);
                    mConsecutiveFailures++;
                    Log.w(TAG, "translate failed (" + mConsecutiveFailures + ")", error);
                    if (mConsecutiveFailures >= MAX_FAILURES) {
                        degrade(error);
                    }
                }
            });
        } catch (Throwable e) {
            mInFlight.remove(original);
            mFailed.add(original);
            degrade(e);
        }
    }

    /** Translation died: switch off, keep playing, say so once. */
    private void degrade(Throwable error) {
        if (mNotified) {
            return;
        }
        mNotified = true;
        mEnabled = false;
        prefs().edit().putBoolean(KEY_ENABLED, false).apply();
        Log.e(TAG, "translation disabled after repeated failures", error);
        Notifier notifier = mNotifier;
        if (notifier != null) {
            String reason = error != null && error.getMessage() != null
                    ? error.getMessage() : "翻译引擎不可用";
            notifier.onTranslationUnavailable(reason);
        }
    }

    private void notifyListener() {
        Runnable listener = mListener;
        if (listener != null) {
            try {
                listener.run();
            } catch (Throwable e) {
                Log.w(TAG, "listener failed", e);
            }
        }
    }

    // ----------------------------------------------------------------- engine ----

    private TranslationEngine engine() {
        TranslationEngine local = mEngine;
        if (local == null) {
            synchronized (this) {
                local = mEngine;
                if (local == null) {
                    local = new MlKitEngine(mContext);
                    mEngine = local;
                }
            }
        }
        return local;
    }

    public void release() {
        TranslationEngine engine = mEngine;
        if (engine != null) {
            try {
                engine.release();
            } catch (Throwable ignored) {
            }
            mEngine = null;
        }
    }

    // ------------------------------------------------------- one-off strings ----

    /**
     * Translates a single string (video title, comment) outside the cue pipeline.
     * The callback runs on the main thread and receives {@code null} on failure.
     */
    public void translateOne(final String lang, final String text,
                             final java.util.function.Consumer<String> callback) {
        if (text == null || text.isEmpty() || looksChinese(text) || callback == null) {
            return;
        }

        String cached = mCache.get(text);
        if (cached != null) {
            callback.accept(cached);
            return;
        }

        final String source = TextUtils.isEmpty(lang) ? "en" : lang;
        try {
            engine().translate(source, text, new TranslationEngine.Callback() {
                @Override
                public void onSuccess(String translated) {
                    if (translated != null && !translated.isEmpty()) {
                        mCache.put(text, translated);
                        appendDisk(text, translated);
                    }
                    callback.accept(translated);
                }

                @Override
                public void onFailure(Throwable error) {
                    Log.w(TAG, "translateOne failed", error);
                    callback.accept(null);
                }
            });
        } catch (Throwable e) {
            Log.w(TAG, "translateOne threw", e);
            callback.accept(null);
        }
    }

    /** Cheap script test: CJK unified ideographs and the common CJK punctuation block. */
    public static boolean looksChinese(String text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------- disk ----

    private SharedPreferences prefs() {
        return mContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private File cacheDir() {
        try {
            File dir = new File(mContext.getCacheDir(), "subtitle_tr");
            if (!dir.exists() && !dir.mkdirs()) {
                return null;
            }
            return dir;
        } catch (Throwable e) {
            return null;
        }
    }

    private File cacheFile(String lang) {
        File dir = cacheDir();
        if (dir == null || TextUtils.isEmpty(lang)) {
            return null;
        }
        return new File(dir, "cache_" + lang + ".tsv");
    }

    private void loadDiskCache(String lang) {
        File file = cacheFile(lang);
        if (file == null || !file.exists()) {
            return;
        }

        final int[] loaded = {0};
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && loaded[0] < DISK_READ_LIMIT) {
                int tab = line.indexOf('\t');
                if (tab <= 0 || tab == line.length() - 1) {
                    continue;
                }
                mCache.put(unescape(line.substring(0, tab)), unescape(line.substring(tab + 1)));
                loaded[0]++;
            }
        } catch (Throwable e) {
            Log.w(TAG, "loadDiskCache failed", e);
        }
    }

    private void appendDisk(String original, String translated) {
        File file = cacheFile(mSourceLang);
        if (file == null) {
            return;
        }

        synchronized (mDiskBuffer) {
            mDiskBuffer.append(escape(original)).append('\t').append(escape(translated)).append('\n');
            if (mDiskBuffer.length() < 8 * 1024) {
                mDiskDirty = true;
                return;
            }
            flush(file);
        }
    }

    public void flushDiskCache() {
        File file = cacheFile(mSourceLang);
        if (file == null) {
            return;
        }
        synchronized (mDiskBuffer) {
            flush(file);
        }
    }

    private void flush(File file) {
        if (!mDiskDirty || mDiskBuffer.length() == 0) {
            return;
        }
        try (BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8))) {
            writer.write(mDiskBuffer.toString());
            writer.flush();
            mDiskBuffer.setLength(0);
            mDiskDirty = false;
        } catch (Throwable e) {
            Log.w(TAG, "flush disk cache failed", e);
            mDiskBuffer.setLength(0);
            mDiskDirty = false;
        }
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n");
    }

    private static String unescape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                char next = value.charAt(++i);
                if (next == 't') {
                    out.append('\t');
                } else if (next == 'n') {
                    out.append('\n');
                } else {
                    out.append(next);
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
