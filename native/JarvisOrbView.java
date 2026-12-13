package com.vamshi.ai;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

public class JarvisOrbView extends View {

    public static final String STATE_IDLE = "IDLE";
    public static final String STATE_LISTENING = "LISTENING";
    public static final String STATE_THINKING = "THINKING";
    public static final String STATE_ACTING = "ACTING";
    public static final String STATE_SPEAKING = "SPEAKING";

    private final Paint outerRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint innerArcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcRect = new RectF();
    private final RectF innerRect = new RectF();

    private String state = STATE_IDLE;
    private boolean devilTheme = false;
    private float phase = 0f;
    private ValueAnimator animator;

    public JarvisOrbView(Context context) {
        super(context);
        init();
    }

    public JarvisOrbView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public JarvisOrbView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        outerRingPaint.setStyle(Paint.Style.STROKE);
        outerRingPaint.setStrokeCap(Paint.Cap.ROUND);

        innerArcPaint.setStyle(Paint.Style.STROKE);
        innerArcPaint.setStrokeCap(Paint.Cap.ROUND);

        corePaint.setStyle(Paint.Style.FILL);
        glowPaint.setStyle(Paint.Style.FILL);

        animator = ValueAnimator.ofFloat(0f, 360f);
        animator.setDuration(3200);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            phase = (float) a.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    public void setState(String newState) {
        if (newState == null) newState = STATE_IDLE;
        this.state = newState;
        invalidate();
    }

    public void setDevilTheme(boolean devil) {
        this.devilTheme = devil;
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (animator != null) animator.cancel();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (animator != null && !animator.isStarted()) animator.start();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f;
        float r = Math.min(w, h) * 0.42f;
        if (r <= 2f) return;

        int primary = getPrimaryColor();
        int secondary = devilTheme ? 0xFFFF6D00 : 0xFF38BDF8;

        double rad = Math.toRadians(phase * 2.0);
        float pulseSpeed = STATE_SPEAKING.equals(state) ? 0.22f
                : (STATE_LISTENING.equals(state) ? 0.16f : 0.08f);
        float pulse = 1f + pulseSpeed * (float) Math.sin(rad);

        glowPaint.setColor((primary & 0x00FFFFFF) | 0x26000000);
        canvas.drawCircle(cx, cy, r * 1.1f * pulse, glowPaint);

        outerRingPaint.setColor(primary);
        outerRingPaint.setStrokeWidth(Math.max(3f, r * 0.12f));
        arcRect.set(cx - r, cy - r, cx + r, cy + r);
        float rotSpeed = STATE_THINKING.equals(state) || STATE_ACTING.equals(state) ? 2.5f : 1.0f;
        float sweepAngle = STATE_IDLE.equals(state) ? 260f : 115f;
        float start = (phase * rotSpeed) % 360f;
        canvas.drawArc(arcRect, start, sweepAngle, false, outerRingPaint);
        if (!STATE_IDLE.equals(state)) {
            canvas.drawArc(arcRect, (start + 180f) % 360f, sweepAngle, false, outerRingPaint);
        }

        float ir = r * 0.68f;
        innerArcPaint.setColor(secondary);
        innerArcPaint.setStrokeWidth(Math.max(2f, r * 0.08f));
        innerRect.set(cx - ir, cy - ir, cx + ir, cy + ir);
        float innerStart = (360f - (phase * 1.6f) % 360f);
        canvas.drawArc(innerRect, innerStart, 210f, false, innerArcPaint);

        corePaint.setColor(primary);
        canvas.drawCircle(cx, cy, r * 0.32f * pulse, corePaint);
    }

    private int getPrimaryColor() {
        if (STATE_ACTING.equals(state)) return 0xFFFFB300;
        if (STATE_THINKING.equals(state)) return devilTheme ? 0xFFFF5252 : 0xFF818CF8;
        if (STATE_SPEAKING.equals(state)) return devilTheme ? 0xFFFF1744 : 0xFF00E5FF;
        if (STATE_LISTENING.equals(state)) return 0xFF22C55E;
        return devilTheme ? 0xFFD50000 : 0xFF00B8D4;
    }
}
