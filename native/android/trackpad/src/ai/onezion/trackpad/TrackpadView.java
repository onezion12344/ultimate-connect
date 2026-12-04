package ai.onezion.trackpad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;

/**
 * The touch surface. It owns only pointer bookkeeping; all gesture semantics
 * live in {@link MouseEngine}.
 */
final class TrackpadView extends View {

    private final MouseEngine engine;
    private final Paint surface = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float radius;

    private int primaryId = -1;
    private int secondaryId = -1;
    private boolean orphaned;

    TrackpadView(Context context, MouseEngine engine) {
        super(context);
        this.engine = engine;
        radius = dp(22);
        surface.setColor(Color.parseColor("#1B1E24"));
        hint.setColor(Color.parseColor("#6C7380"));
        hint.setTextAlign(Paint.Align.CENTER);
        hint.setTextSize(sp(12));
        setBackgroundColor(Color.TRANSPARENT);
    }

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private float sp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v,
                getResources().getDisplayMetrics());
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        rect.set(0, 0, getWidth(), getHeight());
        canvas.drawRoundRect(rect, radius, radius, surface);
        canvas.drawText("单指移动 · 轻点 = 左键", getWidth() / 2f,
                getHeight() / 2f - hint.getTextSize() * 0.4f, hint);
        canvas.drawText("双指轻点 = 右键 · 双指上下 = 滚动", getWidth() / 2f,
                getHeight() / 2f + hint.getTextSize() * 0.9f, hint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        final int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                orphaned = false;
                primaryId = ev.getPointerId(0);
                secondaryId = -1;
                engine.down(ev.getX(0), ev.getY(0), ev.getEventTime());
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (orphaned) return true;
                if (ev.getPointerCount() > 2) {
                    // Three fingers are outside the supported gesture set:
                    // drop everything rather than guess.
                    engine.cancel();
                    primaryId = -1;
                    secondaryId = -1;
                    orphaned = true;
                    return true;
                }
                int idx = ev.getActionIndex();
                int id = ev.getPointerId(idx);
                if (primaryId == -1) {
                    primaryId = id;
                    engine.down(ev.getX(idx), ev.getY(idx), ev.getEventTime());
                } else if (id != primaryId && secondaryId == -1) {
                    secondaryId = id;
                    engine.secondDown(ev.getX(idx), ev.getY(idx), ev.getEventTime());
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (orphaned) return true;
                int pi = ev.findPointerIndex(primaryId);
                if (pi < 0) return true;
                if (secondaryId != -1) {
                    int si = ev.findPointerIndex(secondaryId);
                    if (si < 0) return true;
                    engine.move(ev.getX(pi), ev.getY(pi),
                            ev.getX(si), ev.getY(si), ev.getEventTime());
                } else {
                    engine.move(ev.getX(pi), ev.getY(pi), ev.getEventTime());
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                if (orphaned) return true;
                int idx = ev.getActionIndex();
                int id = ev.getPointerId(idx);
                if (id == secondaryId) {
                    engine.secondUp(ev.getEventTime());
                    secondaryId = -1;
                } else if (id == primaryId) {
                    // The first finger left before the second. End the gesture
                    // and ignore the promoted pointer until all fingers lift,
                    // so it cannot produce a phantom tap.
                    engine.cancel();
                    primaryId = -1;
                    secondaryId = -1;
                    orphaned = true;
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (orphaned) {
                    orphaned = false;
                    primaryId = -1;
                    secondaryId = -1;
                    return true;
                }
                engine.up(ev.getX(0), ev.getY(0), ev.getEventTime());
                primaryId = -1;
                secondaryId = -1;
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                engine.cancel();
                primaryId = -1;
                secondaryId = -1;
                orphaned = false;
                return true;
            }
            default:
                return true;
        }
    }
}
