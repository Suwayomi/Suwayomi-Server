package android.graphics;

import android.annotation.ColorInt;
import android.annotation.ColorLong;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.graphics.Path;
import android.graphics.RectF;
import java.awt.BasicStroke;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.font.TextAttribute;
import java.awt.font.GlyphVector;
import java.awt.geom.AffineTransform;
import java.awt.geom.Ellipse2D;
import java.awt.image.BufferedImage;
import java.text.AttributedString;
import java.util.ArrayList;
import java.util.List;

public final class Canvas {
    private BufferedImage canvasImage;
    private Graphics2D canvas;
    private List<AffineTransform> transformStack = new ArrayList<AffineTransform>();

    private static final String TAG = "Canvas";

    public Canvas(Bitmap bitmap) {
        canvasImage = bitmap.getImage();
        canvas = canvasImage.createGraphics();
    }

    public void drawBitmap(Bitmap sourceBitmap, Rect src, Rect dst, Paint paint) {
        BufferedImage sourceImage = sourceBitmap.getImage();
        BufferedImage sourceImageCropped = sourceImage.getSubimage(src.left, src.top, src.getWidth(), src.getHeight());
        canvas.drawImage(sourceImageCropped, dst.left, dst.top, dst.getWidth(), dst.getHeight(), null);
    }

    /**
     * Draws the src part of the bitmap (all of it when null) scaled to fill dst. The parts of src
     * outside the bitmap are left out, without changing where the rest is drawn.
     */
    public void drawBitmap(@NonNull Bitmap bitmap, @Nullable Rect src, @NonNull RectF dst, @Nullable Paint paint) {
        BufferedImage image = bitmap.getImage();
        Rectangle bounds = new Rectangle(image.getWidth(), image.getHeight());
        Rectangle source = src == null ? bounds : new Rectangle(src.left, src.top, src.getWidth(), src.getHeight());
        Rectangle visible = source.intersection(bounds);
        if (visible.isEmpty() || dst.isEmpty()) {
            return;
        }

        AffineTransform transform = AffineTransform.getTranslateInstance(dst.left, dst.top);
        transform.scale(dst.width() / (double) source.width, dst.height() / (double) source.height);
        transform.translate(visible.x - source.x, visible.y - source.y);

        Object interpolation = canvas.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
        canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, paint != null && paint.isFilterBitmap()
                ? RenderingHints.VALUE_INTERPOLATION_BILINEAR
                : RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        canvas.drawImage(image.getSubimage(visible.x, visible.y, visible.width, visible.height), transform, null);
        canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                interpolation != null ? interpolation : RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
    }

    public void drawBitmap(Bitmap sourceBitmap, float left, float top, Paint paint) {
        BufferedImage sourceImage = sourceBitmap.getImage();
        canvas.drawImage(sourceImage, null, (int) left, (int) top);
    }

    public void drawText(@NonNull char[] text, int index, int count, float x, float y,
            @NonNull Paint paint) {
        drawText(new String(text, index, count), x, y, paint);
    }

    public void drawText(@NonNull String str, float x, float y, @NonNull Paint paint) {
        applyPaint(paint);
        AttributedString text = paint.getTypeface().createWithFallback(str);
        canvas.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB);
        // TODO: fix with fallback fonts
        GlyphVector glyphVector = paint.getTypeface().getFont().createGlyphVector(canvas.getFontRenderContext(), text.getIterator());
        Shape textShape = glyphVector.getOutline();
        switch (paint.getStyle()) {
            case Paint.Style.FILL:
                canvas.drawString(text.getIterator(), x, y);
                break;
            case Paint.Style.STROKE:
                save();
                translate(x, y);
                canvas.draw(textShape);
                restore();
                break;
            case Paint.Style.FILL_AND_STROKE:
                save();
                translate(x, y);
                canvas.draw(textShape);
                canvas.fill(textShape);
                restore();
                break;
        }
    }

    public void drawText(@NonNull String text, int start, int end, float x, float y,
            @NonNull Paint paint) {
        drawText(text.substring(start, end), x, y, paint);
    }

    public void drawText(@NonNull CharSequence text, int start, int end, float x, float y,
            @NonNull Paint paint) {
        String str = text.subSequence(start, end).toString();
        drawText(str, x, y, paint);
    }

    public void drawRoundRect(@NonNull RectF rect, float rx, float ry, @NonNull Paint paint) {
        throw new RuntimeException("Stub!");
    }

    public void drawRoundRect(float left, float top, float right, float bottom, float rx, float ry,
            @NonNull Paint paint) {
        throw new RuntimeException("Stub!");
    }

    public void drawPath(@NonNull Path path, @NonNull Paint paint) {
        throw new RuntimeException("Stub!");
    }

    public void translate(float dx, float dy) {
        if (dx == 0.0f && dy == 0.0f) return;
        // TODO: check this, should translations stack?
        canvas.translate(dx, dy);
    }

    public void scale(float sx, float sy) {
        if (sx == 1.0f && sy == 1.0f) return;
        canvas.scale(sx, sy);
    }

    public final void scale(float sx, float sy, float px, float py) {
        if (sx == 1.0f && sy == 1.0f) return;
        translate(px, py);
        scale(sx, sy);
        translate(-px, -py);
    }

    public void rotate(float degrees) {
        if (degrees == 0.0f) return;
        canvas.rotate(degrees);
    }

    public final void rotate(float degrees, float px, float py) {
        if (degrees == 0.0f) return;
        canvas.rotate(degrees, px, py);
    }

    public int getSaveCount() {
        return transformStack.size();
    }

    public int save() {
        transformStack.add(canvas.getTransform());
        return getSaveCount();
    }

    public void restoreToCount(int saveCount) {
        if (saveCount < 1) {
            throw new IllegalArgumentException(
                    "Underflow in restoreToCount - more restores than saves");
        }
        if (saveCount > getSaveCount()) {
            throw new IllegalArgumentException("Overflow in restoreToCount");

        }
        AffineTransform ts = transformStack.get(saveCount - 1);
        canvas.setTransform(ts);
        while (transformStack.size() >= saveCount) {
            transformStack.remove(transformStack.size() - 1);
        }
    }

    public void restore() {
        restoreToCount(getSaveCount());
    }

    public boolean getClipBounds(@NonNull Rect bounds) {
        Rectangle r = canvas.getClipBounds();
        if (r == null) {
            bounds.left = 0;
            bounds.top = 0;
            bounds.right = canvasImage.getWidth();
            bounds.bottom = canvasImage.getHeight();
            return true;
        }
        bounds.left = r.x;
        bounds.top = r.y;
        bounds.right = r.x + r.width;
        bounds.bottom = r.y + r.height;
        return r.width != 0 && r.height != 0;
    }

    public void drawColor(@ColorInt int colorInt) {
        java.awt.Color color = Color.valueOf(colorInt).toJavaColor();
        canvas.setColor(color);
        canvas.fillRect(0, 0, canvasImage.getWidth(), canvasImage.getHeight());
    }

    public void drawColor(@ColorLong long colorLong) {
        java.awt.Color color = Color.valueOf(colorLong).toJavaColor();
        canvas.setColor(color);
        canvas.fillRect(0, 0, canvasImage.getWidth(), canvasImage.getHeight());
    }

    public void drawPoint(float x, float y, Paint paint) {
        applyPaint(paint);
        Shape shape = paintToShape(paint, x, y);
        if (paint.getStyle() == Paint.Style.FILL) {
            canvas.fill(shape);
        } else {
            canvas.draw(shape);
        }
    }

    private void applyPaint(Paint paint) {
        canvas.setFont(paint.getTypeface().getFont());
        java.awt.Color color = Color.valueOf(paint.getColorLong()).toJavaColor();
        canvas.setColor(color);
        canvas.setStroke(new BasicStroke(paint.getStrokeWidth(), paintToStrokeCap(paint), BasicStroke.JOIN_ROUND));
        if (paint.isAntiAlias()) {
            canvas.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        } else {
            canvas.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
        }
        if (paint.isDither()) {
            canvas.setRenderingHint(RenderingHints.KEY_DITHERING, RenderingHints.VALUE_DITHER_ENABLE);
        } else {
            canvas.setRenderingHint(RenderingHints.KEY_DITHERING, RenderingHints.VALUE_DITHER_DISABLE);
        }
        // TODO: use more from paint?
    }

    private static int paintToStrokeCap(Paint paint) {
        switch (paint.getStrokeCap()) {
            case BUTT:
                return BasicStroke.CAP_BUTT;
            case SQUARE:
                return BasicStroke.CAP_SQUARE;
            case ROUND:
                return BasicStroke.CAP_ROUND;
            default:
                throw new UnsupportedOperationException("Stroke cap " + paint.getStrokeCap() + " not supported");
        }
    }

    private static Shape paintToShape(Paint paint, float x, float y) {
        int width = (int)(paint.getStrokeWidth() * 2);
        if (width <= 0) width = 1;
        int upLeftX = (int) (x - (float) width / 2);
        int upLeftY = (int) (y - (float) width / 2);
        switch (paint.getStrokeCap()) {
            case BUTT:
                return new Rectangle((int)x, (int)y, 1, 1);
            case SQUARE:
                return new Rectangle(upLeftX, upLeftY, width, width);
            case ROUND:
                return new Ellipse2D.Float(upLeftX, upLeftY, width, width);
            default:
                throw new UnsupportedOperationException("Stroke cap " + paint.getStrokeCap() + " not supported");
        }
    }
}
