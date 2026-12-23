// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.mohammedalamkhan.hzlab;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;

/**
 * PitchLab-style Spectrogram visualiser for HzLab.
 * Pure Java, 64-bit safe, no native libraries.
 */
public final class HzLabView extends View {

    // ========================= MODE CONSTANTS (MainActivity compatibility) =========================
    public static final int MODE_INSTRUMENT = 0;
    public static final int MODE_DIAL = 1;
    public static final int MODE_SPECTROGRAM = 2;
    public static final int MODE_CHORDS = 3;
    public static final int MODE_BIG_STROBE = 4;
    public static final String[] MODE_NAMES = {
            "INSTRUMENT", "DIAL & STROBE", "SPECTROGRAM", "CHORDS", "BIG STROBE"
    };

    public interface Listener {
        void onRequestOptions();
        void onRequestPermission();
        void onModeChanged(int mode);
    }

    // ========================= PITCHLAB SPECTROGRAM CONSTANTS =========================
    private static final int PITCH_CLASSES = 12;
    private static final int BINS_PER_SEMITONE = 8;
    private static final int TOTAL_BINS = PITCH_CLASSES * BINS_PER_SEMITONE; // 96

    private static final int MAX_COLS = 220;
    private static final int SPECTRO_SHIFT_PX = 1;

    private static final String[] NOTE_NAMES = {
            "C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"
    };

    // PitchLab gradient: Green (C) -> Cyan -> Blue -> Purple -> Pink -> Orange -> Yellow (B)
    private final int[] spectroPalette = {
            0xff66dd4d, // C
            0xff4cdc7a, // C#
            0xff38d8b0, // D
            0xff2cc8e8, // D#
            0xff3aa0ff, // E
            0xff5e78ff, // F
            0xff9a5cff, // F#
            0xffe04cf2, // G
            0xfff848be, // G#
            0xfff85c82, // A
            0xfff8804a, // A#
            0xfff8e050  // B
    };

    private static final int BG = 0xff000000;
    private static final int GRID = 0xff505050;
    private static final int DIM = 0xff303030;
    private static final int LABEL_STROKE = 0xffc8c8c8;
    private static final int TEXT = 0xffffffff;

    // ========================= STATE =========================
    private final Settings settings;
    private final Listener listener;

    private float density = 1f;
    private int mode = MODE_SPECTROGRAM;

    private float a4Hz = 440f;
    private float minMidi = 48f; // C3
    private float maxMidi = 59f; // B3

    private float currentMidi = -1f;
    private float currentLevel = 0f;

    private Bitmap spectroBitmap;
    private Bitmap spectroTempBitmap;
    private Canvas spectroCanvas;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint transferPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF chartRect = new RectF();
    private final Rect srcRect = new Rect();
    private final RectF dstRect = new RectF();

    private final float[] latestSpectrum = new float[TOTAL_BINS];
    private boolean hasSpectrum = false;

    private boolean showPermission = false;
    private String audioMessage;
    private boolean audioStarted = false;

    private GestureDetector gesture;
    private long lastTapNanos = 0;

    // ========================= CONSTRUCTOR =========================
    public HzLabView(Context context, Settings settings, Listener listener) {
        super(context);
        this.settings = settings;
        this.listener = listener;
        this.mode = settings != null ? settings.viewMode : MODE_SPECTROGRAM;
        this.density = context.getResources().getDisplayMetrics().density;

        transferPaint.setFilterBitmap(true);
        transferPaint.setAntiAlias(true);

        bitmapPaint.setFilterBitmap(true);
        bitmapPaint.setAntiAlias(true);
        bitmapPaint.setDither(true);

        glowPaint.setStyle(Paint.Style.FILL);
        glowPaint.setMaskFilter(new BlurMaskFilter(6f * density, BlurMaskFilter.Blur.NORMAL));

        allocateSpectroBitmaps();

        gesture = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public void onLongPress(MotionEvent e) {
                if (listener != null) listener.onRequestOptions();
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                long now = System.nanoTime();
                if (now - lastTapNanos < 350_000_000L) {
                    if (listener != null) listener.onRequestOptions();
                }
                lastTapNanos = now;
                return true;
            }
        });
    }

    // ========================= MAINACTIVITY API =========================
    public void setPitch(PitchResult result) {
        if (result == null || !result.valid) {
            currentMidi = -1f;
            currentLevel = 0f;
            updateSpectrogramEmpty();
            postInvalidate();
            return;
        }

        currentMidi = (float) result.midiFloat;
        currentLevel = Math.max(0f, Math.min(1f, result.rms));

        if (result.spectro != null && result.spectro.length > 0) {
            pushSpectrum(result.spectro);
        } else {
            updateSpectrogramFromPitch(currentMidi, currentLevel);
            hasSpectrum = false;
            postInvalidate();
        }
    }

    public void setPermissionNeeded(boolean needed) {
        this.showPermission = needed;
        invalidate();
    }

    public void setAudioStarted(boolean started) {
        this.audioStarted = started;
        invalidate();
    }

    public void setAudioError(String message) {
        this.audioMessage = message;
        invalidate();
    }

    public void refreshSettings() {
    if (settings != null) {
        mode = settings.viewMode;
        // settings me A4 ka field naam alag ho sakta hai, isliye default 440f:
        a4Hz = 440f;
    }
    invalidate();
}

    public int getMode() {
        return mode;
    }

    public void setMode(int mode, boolean notify) {
        this.mode = mode;
        if (settings != null) settings.viewMode = mode;
        if (notify && listener != null) listener.onModeChanged(mode);
        invalidate();
    }

    // ========================= SPECTROGRAM ENGINE =========================
    private void allocateSpectroBitmaps() {
        if (spectroBitmap == null || spectroBitmap.isRecycled()) {
            spectroBitmap = Bitmap.createBitmap(MAX_COLS, TOTAL_BINS, Bitmap.Config.ARGB_8888);
            spectroBitmap.eraseColor(Color.BLACK);
            spectroCanvas = new Canvas(spectroBitmap);
        }
        if (spectroTempBitmap == null || spectroTempBitmap.isRecycled()) {
            spectroTempBitmap = Bitmap.createBitmap(MAX_COLS, TOTAL_BINS, Bitmap.Config.ARGB_8888);
            spectroTempBitmap.eraseColor(Color.BLACK);
        }
    }

    public void pushSpectrum(float[] bins) {
        if (bins == null || bins.length == 0) return;

        java.util.Arrays.fill(latestSpectrum, 0f);
        if (bins.length == TOTAL_BINS) {
            System.arraycopy(bins, 0, latestSpectrum, 0, TOTAL_BINS);
        } else {
            for (int i = 0; i < TOTAL_BINS; i++) {
                float pos = i * (bins.length - 1) / (float) (TOTAL_BINS - 1);
                int idx = (int) pos;
                float frac = pos - idx;
                int idx2 = Math.min(idx + 1, bins.length - 1);
                latestSpectrum[i] = bins[idx] * (1f - frac) + bins[idx2] * frac;
            }
        }

        hasSpectrum = true;
        shiftSpectrogramBuffer();

        spectroCanvas.save();
        spectroCanvas.clipRect(MAX_COLS - SPECTRO_SHIFT_PX, 0, MAX_COLS, TOTAL_BINS);
        spectroCanvas.drawColor(Color.BLACK);

        for (int b = 0; b < TOTAL_BINS; b++) {
            float e = latestSpectrum[b];
            if (e < 0.05f) continue;

            int color = binColorForY(b / (float) (TOTAL_BINS - 1), e);
            int alpha = (int) (Math.min(1f, e) * 255f);

            paint.setColor(Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color)));
            paint.setStyle(Paint.Style.FILL);

            int x = MAX_COLS - SPECTRO_SHIFT_PX;
            int y = b;
            spectroCanvas.drawRect(x - 0.5f, y - 2.5f, x + 1.0f, y + 2.5f, paint);
            spectroCanvas.drawRect(x, y - 4f, x + 1f, y + 4f, glowPaint);
        }

        spectroCanvas.restore();
        postInvalidate();
    }

    private void updateSpectrogramEmpty() {
        shiftSpectrogramBuffer();
        spectroCanvas.save();
        spectroCanvas.clipRect(MAX_COLS - SPECTRO_SHIFT_PX, 0, MAX_COLS, TOTAL_BINS);
        spectroCanvas.drawColor(Color.BLACK);
        spectroCanvas.restore();
    }

    private void updateSpectrogramFromPitch(float midi, float level) {
        shiftSpectrogramBuffer();

        spectroCanvas.save();
        spectroCanvas.clipRect(MAX_COLS - SPECTRO_SHIFT_PX, 0, MAX_COLS, TOTAL_BINS);
        spectroCanvas.drawColor(Color.BLACK);

        float range = (maxMidi + 1f) - minMidi;
        if (range <= 0f) range = 12f;

        drawStreakColumn((midi - minMidi) / range, level);

        float midiOctUp = midi + 12f;
        if (midiOctUp <= maxMidi + 1f) drawStreakColumn((midiOctUp - minMidi) / range, level * 0.35f);

        float midiFifth = midi + 7.02f;
        if (midiFifth <= maxMidi + 1f) drawStreakColumn((midiFifth - minMidi) / range, level * 0.22f);

        float midiOctDown = midi - 12f;
        if (midiOctDown >= minMidi - 0.5f) drawStreakColumn((midiOctDown - minMidi) / range, level * 0.20f);

        spectroCanvas.restore();
    }

    private void shiftSpectrogramBuffer() {
        allocateSpectroBitmaps();
        Canvas tc = new Canvas(spectroTempBitmap);
        tc.drawColor(Color.BLACK);
        tc.drawBitmap(spectroBitmap, -SPECTRO_SHIFT_PX, 0, transferPaint);

        Bitmap old = spectroBitmap;
        spectroBitmap = spectroTempBitmap;
        spectroTempBitmap = old;
        spectroCanvas.setBitmap(spectroBitmap);
    }

    private void drawStreakColumn(float normY, float energy) {
        if (normY < -0.08f || normY > 1.08f || energy <= 0.02f) return;

        int centerBin = Math.round(normY * (TOTAL_BINS - 1));
        int spread = (int) (BINS_PER_SEMITONE * 1.35f);

        for (int dy = -spread; dy <= spread; dy++) {
            int bin = centerBin + dy;
            if (bin < 0 || bin >= TOTAL_BINS) continue;

            float dist = dy / (float) spread;
            float gauss = (float) Math.exp(-(dist * dist) * 3.2f);
            float binEnergy = energy * gauss;
            if (binEnergy < 0.03f) continue;

            float normBinY = bin / (float) (TOTAL_BINS - 1);
            int color = binColorForY(normBinY, binEnergy);
            int alpha = (int) (Math.min(1f, binEnergy) * 255f);

            int x = MAX_COLS - SPECTRO_SHIFT_PX;
            int y = TOTAL_BINS - 1 - bin;

            paint.setColor(Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color)));
            paint.setStyle(Paint.Style.FILL);
            spectroCanvas.drawRect(x - 1f, y - 1f, x + 1.5f, y + 1.5f, paint);

            int glowAlpha = (int) (alpha * 0.35f);
            glowPaint.setColor(Color.argb(glowAlpha, Color.red(color), Color.green(color), Color.blue(color)));
            spectroCanvas.drawRect(x - 1.5f, y - 2.5f, x + 2f, y + 2.5f, glowPaint);
        }
    }

    private int binColorForY(float normY, float energy) {
        float scaled = Math.max(0f, Math.min(1f, normY)) * (spectroPalette.length - 1);
        int idx = (int) scaled;
        int idx2 = Math.min(idx + 1, spectroPalette.length - 1);
        float frac = scaled - idx;

        int c1 = spectroPalette[idx];
        int c2 = spectroPalette[idx2];

        int r = (int) (Color.red(c1) * (1f - frac) + Color.red(c2) * frac);
        int g = (int) (Color.green(c1) * (1f - frac) + Color.green(c2) * frac);
        int b = (int) (Color.blue(c1) * (1f - frac) + Color.blue(c2) * frac);

        float bright = Math.max(0f, energy - 0.45f) / 0.55f;
        bright = Math.min(1f, bright) * 0.55f;
        r = (int) (r + (255 - r) * bright);
        g = (int) (g + (245 - g) * bright);
        b = (int) (b + (180 - b) * bright * 0.6f);

        return Color.rgb(clamp255(r), clamp255(g), clamp255(b));
    }

    // ========================= DRAWING =========================
    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        allocateSpectroBitmaps();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(BG);

        final float w = getWidth();
        final float h = getHeight();
        if (w <= 0 || h <= 0) return;

        final float labelLeft = dp(6);
        final float labelBoxW = dp(24);
        final float sharpSpace = dp(11);
        final float labelRight = labelLeft + labelBoxW + sharpSpace;

        final float chartLeft = labelRight + dp(4);
        final float chartTop = dp(12);
        final float chartBottom = h - dp(12);
        final float chartRight = w - dp(2);

        chartRect.set(chartLeft, chartTop, chartRight, chartBottom);

        drawSpectrogram(canvas, chartRect);
        drawNoteGridAndLabels(canvas, chartLeft, chartTop, chartBottom, labelLeft, labelBoxW);
        drawCurrentPitchIndicator(canvas, chartRect);
    }

    private void drawSpectrogram(Canvas canvas, RectF rect) {
        if (spectroBitmap == null) return;

        srcRect.set(0, 0, MAX_COLS, TOTAL_BINS);
        dstRect.set(rect.left, rect.top, rect.right, rect.bottom);

        paint.setColor(0xff050505);
        paint.setStyle(Paint.Style.FILL);
        canvas.drawRect(rect, paint);

        canvas.drawBitmap(spectroBitmap, srcRect, dstRect, bitmapPaint);
    }

    private void drawNoteGridAndLabels(Canvas canvas, float chartLeft, float chartTop,
                                       float chartBottom, float labelLeft, float boxW) {
        final float chartH = chartBottom - chartTop;
        final float boxH = dp(16);
        final float cut = dp(4.5f);
        final float textSize = sp(15f);

        for (int pc = 0; pc < PITCH_CLASSES; pc++) {
            float frac = (pc + 0.5f) / (float) PITCH_CLASSES;
            float y = chartBottom - frac * chartH;

            stroke.setColor(pc == 0 ? DIM : GRID);
            stroke.setStrokeWidth(dp(1f));
            stroke.setStyle(Paint.Style.STROKE);
            canvas.drawLine(chartLeft, y, canvas.getWidth() - dp(2), y, stroke);

            float left = labelLeft;
            float top = y - boxH / 2f;
            float right = left + boxW;
            float bottom = top + boxH;

            path.reset();
            path.moveTo(left + cut, top);
            path.lineTo(right - cut, top);
            path.lineTo(right, top + cut);
            path.lineTo(right, bottom - cut);
            path.lineTo(right - cut, bottom);
            path.lineTo(left + cut, bottom);
            path.lineTo(left, bottom - cut);
            path.lineTo(left, top + cut);
            path.close();

            stroke.setColor(LABEL_STROKE);
            stroke.setStrokeWidth(dp(1.8f));
            stroke.setStyle(Paint.Style.STROKE);
            canvas.drawPath(path, stroke);

            String note = NOTE_NAMES[pc];
            boolean isSharp = note.endsWith("#");
            String base = isSharp ? note.substring(0, note.length() - 1) : note;

            paint.setColor(TEXT);
            paint.setStyle(Paint.Style.FILL);
            paint.setTypeface(Typeface.MONOSPACE);
            paint.setTextSize(textSize);
            paint.setTextAlign(Paint.Align.CENTER);

            Paint.FontMetrics fm = paint.getFontMetrics();
            float textY = top + boxH / 2f - (fm.ascent + fm.descent) / 2f;

            canvas.drawText(base, left + boxW / 2f, textY, paint);

            if (isSharp) {
                paint.setTextAlign(Paint.Align.LEFT);
                paint.setTextSize(textSize * 0.92f);
                canvas.drawText("#", right + dp(1.5f), textY, paint);
            }
        }
    }

    private void drawCurrentPitchIndicator(Canvas canvas, RectF rect) {
        if (currentMidi < 0f) return;

        float range = (maxMidi + 1f) - minMidi;
        float norm = (currentMidi - minMidi) / range;
        if (norm < 0f || norm > 1f) return;

        float y = rect.bottom - norm * rect.height();

        paint.setColor(0x66ffffff);
        paint.setStrokeWidth(dp(1.2f));
        paint.setStyle(Paint.Style.STROKE);
        canvas.drawLine(rect.left, y, rect.right, y, paint);
    }

    // ========================= TOUCH =========================
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (gesture != null) gesture.onTouchEvent(event);

        if (event.getAction() == MotionEvent.ACTION_UP) {
            float x = event.getX();
            float w = getWidth();
            if (x < w * 0.15f) {
                // Left swipe edge -> previous mode
                int newMode = (mode - 1 + MODE_NAMES.length) % MODE_NAMES.length;
                setMode(newMode, true);
            } else if (x > w * 0.85f) {
                // Right swipe edge -> next mode
                int newMode = (mode + 1) % MODE_NAMES.length;
                setMode(newMode, true);
            }
        }
        return true;
    }

    // ========================= UTILS =========================
    private float dp(float v) {
        return v * density;
    }

    private float sp(float v) {
        return v * getResources().getDisplayMetrics().scaledDensity;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (spectroBitmap != null && !spectroBitmap.isRecycled()) {
            spectroBitmap.recycle();
            spectroBitmap = null;
        }
        if (spectroTempBitmap != null && !spectroTempBitmap.isRecycled()) {
            spectroTempBitmap.recycle();
            spectroTempBitmap = null;
        }
    }
}
