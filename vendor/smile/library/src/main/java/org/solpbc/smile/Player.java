// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
package org.solpbc.smile;

import android.graphics.*;
import java.nio.*;

public final class Player implements AutoCloseable {
  static {
    System.loadLibrary("player");
  }
  private static native long open(byte[] xml, int mode, int color);
  private static native ByteBuffer info(long handle, int field);
  public enum LoadMode { STRICT, LOOSE }
  public final String title, description, warnings;
  private final float[] lengths, gaps;
  private final FloatBuffer[] moving;
  private String field(int key) {
    ByteBuffer data = info(handle, key);
    return data == null ? "" : java.nio.charset.StandardCharsets.UTF_8.decode(data).toString();
  }
  public static int squareSide(int width, int height, int inset, boolean round) {
    double free = Math.max(0, Math.min(width, height) - 2.0 * Math.max(0, inset));
    return (int) (round ? free / Math.sqrt(2) : free);
  }
  private static native String error(long handle);
  private static native void release(long handle);
  private static native void reset(long handle);
  private static native int queue(long handle, long at, String id, int kind, float value);
  private static native ByteBuffer pixels(long handle, int index);
  private static native ByteBuffer text(long handle, int index);
  private static native int setLabel(long handle, String id, byte[] value);
  private final String[] labels;
  private final String[] initialLabels;
  private final Paint[] fonts;
  private final Bitmap[] layers;
  private final RectF bounds = new RectF();
  private final Paint erase = new Paint();
  private final Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG);
  private static native ByteBuffer span(long handle, int index);
  private static native long sample(long handle, long ms, float width, float height);

  boolean rebuildPaths;
  private long handle;
  private final FloatBuffer rows;
  private final Path[] paths;
  private final Ramp[] ramps;
  private final DashPathEffect[] dashes;
  private final float[] phases;
  private final float[] pattern = new float[2];
  private static final Paint.Cap[] CAPS = {Paint.Cap.BUTT, Paint.Cap.ROUND, Paint.Cap.SQUARE};
  private static final Paint.Join[] JOINS = {Paint.Join.MITER, Paint.Join.ROUND, Paint.Join.BEVEL};
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Matrix matrix = new Matrix();
  private final float[] m = {1, 0, 0, 0, 1, 0, 0, 0, 1};

  public Player(byte[] xml) {
    this(xml, LoadMode.STRICT, 0);
  }
  public Player(byte[] xml, LoadMode mode, int color) {
    if (xml == null || mode == null || xml.length > 65536)
      throw new IllegalArgumentException("Expected mode and up to 65536 bytes");
    handle = open(xml, mode.ordinal(), color);
    if (handle == 0)
      throw new IllegalStateException("load failed");
    String reason = error(handle);
    if (!reason.isEmpty()) {
      close();
      throw new IllegalArgumentException(reason);
    }
    title = field(0);
    description = field(1);
    warnings = field(2);
    rows = buffer(-1);
    paths = new Path[rows.capacity() / 24];
    ramps = new Ramp[paths.length * 2];
    labels = new String[paths.length];
    fonts = new Paint[paths.length];
    layers = new Bitmap[paths.length];
    dashes = new DashPathEffect[paths.length];
    phases = new float[paths.length];
    lengths = new float[paths.length];
    gaps = new float[paths.length];
    moving = new FloatBuffer[paths.length];
    for (int i = 0; i < paths.length; ++i) {
      if (rows.get(i * 24 + 6) == 6) {
        labels[i] = java.nio.charset.StandardCharsets.UTF_8.decode(text(handle, i)).toString();
        Paint font = fonts[i] = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        font.setTextSize(rows.get(i * 24 + 9));
        font.setTextAlign(new Paint.Align[] {
            Paint.Align.LEFT, Paint.Align.CENTER, Paint.Align.RIGHT}[(int) rows.get(i * 24 + 10)]);
        String family =
            new String[] {"serif", "sans-serif", "monospace"}[(int) rows.get(i * 24 + 16)];
        font.setTypeface(
            Typeface.create(family, (int) rows.get(i * 24 + 17) + 2 * (int) rows.get(i * 24 + 18)));
      }
      if (rows.get(i * 24 + 6) == 5) {
        layers[i] = Bitmap.createBitmap(
            (int) rows.get(i * 24 + 16), (int) rows.get(i * 24 + 17), Bitmap.Config.ARGB_8888);
        layers[i].copyPixelsFromBuffer(pixels(handle, i));
      }
      if (rows.get(i * 24 + 6) == 2) {
        if (rows.get(i * 24 + 23) == 1)
          moving[i] = buffer(i);
        paths[i] = path(buffer(i), new Path());
        if (rows.get(i * 24 + 18) == 1)
          paths[i].setFillType(Path.FillType.EVEN_ODD);
      }
    }
    initialLabels = labels.clone();
  }
  public void setText(String id, String value) {
    alive();
    if (id == null || id.length() > 63 || value == null || value.length() > 256
        || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(value))
      throw new IllegalArgumentException("Invalid label");
    int i = setLabel(handle, id, value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    if (i < 0) throw new IllegalArgumentException(error(handle));
    labels[i] = value;
  }
  private FloatBuffer buffer(int index) {
    return span(handle, index).order(ByteOrder.nativeOrder()).asFloatBuffer().asReadOnlyBuffer();
  }
  private static Path path(FloatBuffer b, Path p) {
    p.rewind();
    b.rewind();
    while (b.hasRemaining()) {
      switch ((int) b.get()) {
        case 0:
          p.moveTo(b.get(), b.get());
          break;
        case 1:
          p.lineTo(b.get(), b.get());
          break;
        case 2:
          p.cubicTo(b.get(), b.get(), b.get(), b.get(), b.get(), b.get());
          break;
        case 3:
          p.quadTo(b.get(), b.get(), b.get(), b.get());
          break;
        case 4:
          p.close();
          break;
        default:
          throw new IllegalStateException("bad path");
      }
    }
    return p;
  }
  private void alive() {
    if (handle == 0)
      throw new IllegalStateException("closed");
  }
  public void reset() {
    alive();
    reset(handle);
    System.arraycopy(initialLabels, 0, labels, 0, labels.length);
  }
  public enum Property {
    BEGIN,
    ROTATE,
    FILL_OPACITY,
    STROKE_OPACITY,
    SCALE,
    TRANSLATE_X,
    TRANSLATE_Y,
    OPACITY,
    FILL,
    STROKE,
    X,
    Y,
    RADIUS,
    WIDTH,
    HEIGHT,
    STROKE_WIDTH,
    END,
    SCALE_LOCAL
  }
  public void input(long at, String id, Property kind, float v) {
    alive();
    if (queue(handle, at, id, kind == null ? -1 : kind.ordinal(), v) != 0)
      throw new IllegalArgumentException(error(handle));
  }
  public long draw(Canvas c, long ms, float w, float h) {
    alive();
    long wake = sample(handle, ms, w, h);
    if (wake < -1)
      throw new IllegalArgumentException(error(handle));
    render(c, 0, paths.length);
    return wake;
  }
  private void render(Canvas c, int first, int end) {
    for (int i = first; i < end; ++i) {
      int j = i * 24, kind = (int) rows.get(j + 6);

      if (kind == 11 || (kind == 0 && rows.get(j + 7) == 0)) {
        i = (int) rows.get(j + 23) - 1;
        continue;
      }
      if (kind == 2 && (rebuildPaths || moving[i] != null)) {
        paths[i] = moving[i] == null ? path(buffer(i), new Path()) : path(moving[i], paths[i]);
        if (rows.get(j + 18) == 1)
          paths[i].setFillType(Path.FillType.EVEN_ODD);
      }
      float x = rows.get(j + 7), y = rows.get(j + 8), r = rows.get(j + 9);
      float b = rows.get(j + 10);
      if (kind < 5 && kind != 0 && kind != 2 && (r == 0 || (kind != 1 && b == 0)))
        continue;
      m[0] = rows.get(j);
      m[3] = rows.get(j + 1);
      m[1] = rows.get(j + 2);
      m[4] = rows.get(j + 3);
      m[2] = rows.get(j + 4);
      m[5] = rows.get(j + 5);
      matrix.setValues(m);
      if (kind >= 7 && kind <= 9) {
        int limit = (int) rows.get(j + 23);
        if (r > 0 && (kind == 8 || b > 0)) {
          c.save();
          clip.rewind();
          if (kind == 8)
            clip.addCircle(x, y, r, Path.Direction.CW);
          else
            clip.addRect(x, y, x + r, y + b, Path.Direction.CW);
          clip.transform(matrix);
          c.clipPath(clip);
          if (kind == 9)
            c.saveLayer(null, null);
          render(c, i + 1, limit);
          if (kind == 9)
            c.restore();
          c.restore();
        }
        i = limit - 1;
        continue;
      }
      if (kind == 0 || kind == 10) {
        int limit = (int) rows.get(j + 23);
        if (kind == 10) {
          erase.setBlendMode(BlendMode.DST_OUT);
          erase.setAlpha(Math.round(x * 255));
          c.saveLayer(null, erase);
        } else if (x < 1)
          c.saveLayerAlpha(null, Math.round(x * 255));
        else
          c.save();
        if (r > 0) {
          clip.rewind();
          clip.addRect(0, 0, r, b, Path.Direction.CW);
          clip.transform(matrix);
          c.clipPath(clip);
        }
        render(c, i + 1, limit);
        c.restore();
        i = limit - 1;
        continue;
      }
      c.save();
      c.concat(matrix);
      if (kind == 6) {
        if (rows.get(j + 11) >= 0) {
          fonts[i].setColor((int) rows.get(j + 11) | Math.round(rows.get(j + 12) * 255) << 24);
          c.drawText(labels[i], x, y, fonts[i]);
        }
        c.restore();
        continue;
      }
      if (kind == 5) {
        bounds.set(x, y, x + r, y + b);
        c.drawBitmap(layers[i], null, bounds, filter);
        c.restore();
        continue;
      }
      for (int a = 11; a <= 13; a += 2) {
        int color = (int) rows.get(j + a);
        if (color == -1 || rows.get(j + a + 1) == 0 || (a == 13 && rows.get(j + 15) == 0))
          continue;
        if (color <= -3) {
          int k = i * 2 + (a - 11) / 2;
          if (ramps[k] == null)
            ramps[k] = new Ramp(rows, -3 - color);
          paint.setShader(ramps[k].shader(rows, kind, x, y, r, kind == 1 ? r : b));
        } else {
          paint.setShader(null);
        }
        paint.setBlendMode(color == -2 ? BlendMode.DST_OUT : BlendMode.SRC_OVER);
        paint.setColor(Math.max(0, color) | Math.round(rows.get(j + a + 1) * 255) << 24);
        paint.setStyle(a == 11 ? Paint.Style.FILL : Paint.Style.STROKE);
        paint.setStrokeWidth(rows.get(j + 15));
        paint.setStrokeCap(CAPS[(int) rows.get(j + 16)]);
        paint.setStrokeJoin(JOINS[(int) rows.get(j + 17)]);
        paint.setStrokeMiter(rows.get(j + 22));
        if (a == 13 && rows.get(j + 19) + rows.get(j + 20) > 0) {
          float phase = rows.get(j + 21);
          if (dashes[i] == null || phase != phases[i]
              || lengths[i] != rows.get(j + 19) || gaps[i] != rows.get(j + 20)) {
            pattern[0] = lengths[i] = rows.get(j + 19);
            pattern[1] = gaps[i] = rows.get(j + 20);
            dashes[i] = new DashPathEffect(pattern, phase);
            phases[i] = phase;
          }
          paint.setPathEffect(dashes[i]);
        } else
          paint.setPathEffect(null);
        switch (kind) {
          case 1:
            c.drawCircle(x, y, r, paint);
            break;
          case 2:
            c.drawPath(paths[i], paint);
            break;
          case 3:
            c.drawOval(x - r, y - b, x + r, y + b, paint);
            break;
          case 4:
            float rx = rows.get(j + 23);
            c.drawRoundRect(x, y, x + r, y + b, Math.min(rx, r / 2), Math.min(rx, b / 2), paint);
            break;
          default:
            throw new IllegalStateException("unknown mark");
        }
      }
      c.restore();
    }
  }
  // Android shaders are immutable. Rebuild only after geometry or stops change.
  private static final class Ramp {
    final int start;
    final int[] colors;
    final float[] offsets;
    Shader shader;
    float a, b, u, v;
    Ramp(FloatBuffer rows, int first) {
      start = first * 24;
      colors = new int[4 * ((int) rows.get(start + 23) - first - 2) + 1];
      offsets = new float[colors.length];
      for (int i = 0; i < offsets.length; i += 4) {
        offsets[i] = rows.get(start + (i / 4 + 1) * 24 + 7);
        if (i > 0)
          for (int k = 1; k < 4; ++k)
            offsets[i - k] = offsets[i] + (offsets[i - 4] - offsets[i]) * k / 4;
      }
    }
    Shader shader(FloatBuffer rows, int kind, float x, float y, float rx, float ry) {
      boolean radial = rows.get(start + 16) == 1;
      boolean box = rows.get(start + 17) == 1, rect = kind == 4;
      float left = box ? x - (rect ? 0 : rx) : 0, top = box ? y - (rect ? 0 : ry) : 0;
      float w = box ? rx * (rect ? 1 : 2) : 1, h = box ? ry * (rect ? 1 : 2) : 1;
      float ax = left + rows.get(start + 7) * w, ay = top + rows.get(start + 8) * h;
      float bx = (radial ? 0 : left) + rows.get(start + 9) * w;
      float by = radial ? 0 : top + rows.get(start + 10) * h;
      boolean dirty = shader == null || ax != a || ay != b || bx != u || by != v;
      for (int i = 0; i < colors.length; i += 4) {
        int pos = start + (i / 4 + 1) * 24;
        int color = (int) rows.get(pos + 11) | Math.round(rows.get(pos + 12) * 255) << 24;
        dirty |= colors[i] != color;
        colors[i] = color;
      }
      if (dirty) {
        // Approximate straight-alpha SVG interpolation on a premultiplied canvas.
        for (int i = 4; i < colors.length; i += 4) {
          int from = colors[i - 4], to = colors[i];
          for (int k = 1; k < 4; ++k) {
            int rgba = 0;
            for (int shift = 0; shift <= 24; shift += 8) {
              int l = (from >> shift) & 255, r = (to >> shift) & 255;
              rgba |= ((l * k + r * (4 - k) + 2) / 4) << shift;
            }
            colors[i - k] = rgba;
          }
        }
        a = ax;
        b = ay;
        u = bx;
        v = by;
        shader = radial
            ? new RadialGradient(a, b, Math.max(u, Float.MIN_NORMAL), colors, offsets, Shader.TileMode.CLAMP)
            : new LinearGradient(a, b, u, v, colors, offsets, Shader.TileMode.CLAMP);
      }
      return shader;
    }
  }
  private final Path clip = new Path();
  @Override
  public void close() {
    if (handle != 0)
      release(handle);
    handle = 0;
  }
}
