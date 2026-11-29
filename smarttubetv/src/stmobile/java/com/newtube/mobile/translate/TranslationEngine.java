package com.newtube.mobile.translate;

/**
 * NEWTUBE(translate): the seam between the subtitle pipeline and whichever on-device
 * translation model is active.
 *
 * Two implementations ship:
 * <ul>
 *   <li>{@link MlKitEngine} - Google ML Kit, bundled, always available, used as the
 *       fallback and as the default in this build.</li>
 *   <li>{@code NllbEngine} - NLLB-200 600M through ONNX Runtime, isolated in its own
 *       {@code :nllb} process. Not part of this build yet; it plugs in here without
 *       touching the player.</li>
 * </ul>
 *
 * Implementations MUST NOT block the caller: {@link #translate} is called from the
 * media3 cue callback (main thread) and answers later through {@link Callback}.
 */
public interface TranslationEngine {

    /** True when the engine can serve this source language right now. */
    boolean supports(String sourceLangCode);

    /**
     * Translate {@code text} and answer through {@code callback}. May be called far more
     * often than it can answer; implementations are expected to queue internally.
     * Never throws: failures are reported through {@link Callback#onFailure}.
     */
    void translate(String sourceLangCode, String text, Callback callback);

    /** Warm the model up (no-op when nothing needs downloading). */
    void warmUp(String sourceLangCode);

    /** Human readable id, e.g. "ML Kit" / "NLLB-200". */
    String name();

    /** Process-wide teardown (model unload, service unbind). */
    void release();

    interface Callback {
        void onSuccess(String translated);

        void onFailure(Throwable error);
    }
}
