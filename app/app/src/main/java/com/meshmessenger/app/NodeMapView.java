package com.meshmessenger.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// v1.24 node map, like the official Meshtastic app: nodes with a
// known position plotted on OpenStreetMap tiles. No map library
// (sideloaded app, no Play services): slippy tiles are fetched
// over HTTPS, cached on disk in the app cache, and reused
// offline. With no tiles (offline, never cached) markers still
// plot on a plain grid so positions are never hidden.
// Tiles: © OpenStreetMap contributors (attribution drawn on map).
public class NodeMapView extends View {
    public interface Listener {
        void onNodeTapped(Engine.Person person);
    }

    private static final int TILE = 256;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService fetchPool = Executors.newFixedThreadPool(4);
    private final Map<String, Bitmap> memoryCache =
            new LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, Bitmap> eldest) {
                    return size() > 96;
                }
            };
    private final java.util.Set<String> inFlight =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private final java.util.Set<String> failed =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private List<Engine.Person> nodes = new ArrayList<>();
    private Listener listener;
    private int selectedNum = 0;
    private double centerLat = 49.1828d;   // Deer Lake default
    private double centerLon = -57.4154d;
    private int zoom = 11;
    private boolean fittedOnce = false;
    private boolean anyTileDrawn = false;
    private float density = 1.0f;

    private float downX, downY, lastX, lastY;
    private boolean dragged = false;
    private final ScaleGestureDetector scaler;

    public NodeMapView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        setBackgroundColor(Color.rgb(13, 20, 28));
        setContentDescription("Node map. Drag to move, pinch to zoom, tap a marker for node details.");
        scaler = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScale(ScaleGestureDetector d) {
                        float f = d.getScaleFactor();
                        if (f > 1.25f) { zoomBy(1); return true; }
                        if (f < 0.8f) { zoomBy(-1); return true; }
                        return false;
                    }
                });
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setNodes(List<Engine.Person> list) {
        nodes = list == null ? new ArrayList<Engine.Person>() : list;
        if (!fittedOnce && getWidth() > 0) {
            fitToNodes();
        }
        invalidate();
    }

    public void setSelectedNum(int num) {
        selectedNum = num;
        invalidate();
    }

    public void zoomBy(int delta) {
        int next = Logic.clampZoom(zoom + delta);
        if (next != zoom) {
            zoom = next;
            failed.clear();
            invalidate();
        }
    }

    public void centerOn(Engine.Person person) {
        if (person != null && person.hasPosition) {
            centerLat = person.latitude;
            centerLon = person.longitude;
            if (zoom < 12) zoom = 12;
            fittedOnce = true;
            invalidate();
        }
    }

    // Frame every positioned node (own node included). One node:
    // centre on it at a useful zoom. None: keep Deer Lake view.
    public void fitToNodes() {
        double minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
        int count = 0;
        Engine.Person only = null;
        for (Engine.Person p : nodes) {
            if (!p.hasPosition) continue;
            count++;
            only = p;
            minLat = Math.min(minLat, p.latitude);
            maxLat = Math.max(maxLat, p.latitude);
            minLon = Math.min(minLon, p.longitude);
            maxLon = Math.max(maxLon, p.longitude);
        }
        if (count == 0) return;
        fittedOnce = true;
        if (count == 1) {
            centerLat = only.latitude;
            centerLon = only.longitude;
            zoom = 13;
            invalidate();
            return;
        }
        centerLat = (minLat + maxLat) / 2.0d;
        centerLon = (minLon + maxLon) / 2.0d;
        int w = Math.max(200, getWidth());
        int h = Math.max(200, getHeight());
        for (int z = 16; z >= 3; z--) {
            double dx = Math.abs(Logic.worldX(maxLon, z) - Logic.worldX(minLon, z));
            double dy = Math.abs(Logic.worldY(minLat, z) - Logic.worldY(maxLat, z));
            if (dx < w * 0.8d && dy < h * 0.8d) {
                zoom = z;
                break;
            }
            zoom = 3;
        }
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        if (!fittedOnce && w > 0) fitToNodes();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        scaler.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                dragged = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (e.getPointerCount() == 1) {
                    float dx = e.getX() - lastX;
                    float dy = e.getY() - lastY;
                    if (Math.abs(e.getX() - downX) + Math.abs(e.getY() - downY) > 14 * density) {
                        dragged = true;
                    }
                    if (dragged) {
                        double cx = Logic.worldX(centerLon, zoom) - dx;
                        double cy = Logic.worldY(centerLat, zoom) - dy;
                        centerLon = Logic.longitudeAtWorldX(cx, zoom);
                        centerLat = Logic.latitudeAtWorldY(cy, zoom);
                        fittedOnce = true;
                        invalidate();
                    }
                    lastX = e.getX();
                    lastY = e.getY();
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (!dragged) {
                    Engine.Person hit = markerAt(e.getX(), e.getY());
                    if (hit != null && listener != null) {
                        selectedNum = hit.num;
                        invalidate();
                        listener.onNodeTapped(hit);
                    }
                }
                return true;
            default:
                return true;
        }
    }

    private float[] screenXY(Engine.Person p) {
        double cx = Logic.worldX(centerLon, zoom);
        double cy = Logic.worldY(centerLat, zoom);
        float x = (float) (getWidth() / 2.0d + Logic.worldX(p.longitude, zoom) - cx);
        float y = (float) (getHeight() / 2.0d + Logic.worldY(p.latitude, zoom) - cy);
        return new float[]{x, y};
    }

    private Engine.Person markerAt(float x, float y) {
        Engine.Person best = null;
        double bestDist = 52 * density;
        for (Engine.Person p : nodes) {
            if (!p.hasPosition) continue;
            float[] xy = screenXY(p);
            double d = Math.hypot(xy[0] - x, xy[1] - y);
            if (d < bestDist) {
                bestDist = d;
                best = p;
            }
        }
        return best;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        anyTileDrawn = false;
        drawTiles(canvas);
        if (!anyTileDrawn) {
            drawOfflineGrid(canvas);
        }
        drawMarkers(canvas);
        drawAttribution(canvas);
    }

    private void drawTiles(Canvas canvas) {
        double cx = Logic.worldX(centerLon, zoom);
        double cy = Logic.worldY(centerLat, zoom);
        double left = cx - getWidth() / 2.0d;
        double top = cy - getHeight() / 2.0d;
        int tileMinX = (int) Math.floor(left / TILE);
        int tileMaxX = (int) Math.floor((left + getWidth()) / TILE);
        int tileMinY = (int) Math.floor(top / TILE);
        int tileMaxY = (int) Math.floor((top + getHeight()) / TILE);
        int maxTile = (1 << zoom) - 1;
        paint.setFilterBitmap(true);
        for (int tx = tileMinX; tx <= tileMaxX; tx++) {
            for (int ty = tileMinY; ty <= tileMaxY; ty++) {
                if (ty < 0 || ty > maxTile) continue;
                int wrappedX = ((tx % (maxTile + 1)) + maxTile + 1) % (maxTile + 1);
                float dx = (float) (tx * (double) TILE - left);
                float dy = (float) (ty * (double) TILE - top);
                Bitmap bmp = tile(zoom, wrappedX, ty);
                if (bmp != null) {
                    anyTileDrawn = true;
                    canvas.drawBitmap(bmp, null,
                            new RectF(dx, dy, dx + TILE, dy + TILE), paint);
                }
            }
        }
    }

    private void drawOfflineGrid(Canvas canvas) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.0f);
        paint.setColor(Color.rgb(35, 49, 63));
        for (int x = 0; x < getWidth(); x += TILE) {
            canvas.drawLine(x, 0, x, getHeight(), paint);
        }
        for (int y = 0; y < getHeight(); y += TILE) {
            canvas.drawLine(0, y, getWidth(), y, paint);
        }
        paint.setStyle(Paint.Style.FILL);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(13 * density);
        paint.setColor(Color.rgb(148, 163, 180));
        canvas.drawText("No map tiles yet — offline or not cached.",
                getWidth() / 2.0f, 28 * density, paint);
        canvas.drawText("Markers still show true positions.",
                getWidth() / 2.0f, 48 * density, paint);
    }

    private void drawMarkers(Canvas canvas) {
        for (Engine.Person p : nodes) {
            if (!p.hasPosition) continue;
            float[] xy = screenXY(p);
            if (xy[0] < -80 || xy[1] < -80
                    || xy[0] > getWidth() + 80 || xy[1] > getHeight() + 80) {
                continue;
            }
            boolean selected = p.num == selectedNum;
            float r = (p.isSelf ? 13 : 11) * density;
            // Pin: circle + point, own node accent, others amber/blue.
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(90, 0, 0, 0));
            canvas.drawCircle(xy[0] + 2 * density, xy[1] - r + 2 * density, r, paint);
            paint.setColor(p.isSelf ? Color.rgb(52, 211, 153)
                    : Color.rgb(245, 181, 68));
            android.graphics.Path pin = new android.graphics.Path();
            pin.moveTo(xy[0], xy[1]);
            pin.lineTo(xy[0] - r * 0.72f, xy[1] - r * 1.35f);
            pin.lineTo(xy[0] + r * 0.72f, xy[1] - r * 1.35f);
            pin.close();
            canvas.drawPath(pin, paint);
            canvas.drawCircle(xy[0], xy[1] - r * 1.55f, r, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth((selected ? 3.0f : 2.0f) * density);
            paint.setColor(selected ? Color.WHITE : Color.rgb(9, 13, 18));
            canvas.drawCircle(xy[0], xy[1] - r * 1.55f, r, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.rgb(9, 13, 18));
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setFakeBoldText(true);
            paint.setTextSize(10 * density);
            String glyph = p.isSelf ? "★"
                    : (p.shortName != null && !p.shortName.isEmpty()
                            ? p.shortName.substring(0, Math.min(2, p.shortName.length()))
                            : "•");
            canvas.drawText(glyph, xy[0], xy[1] - r * 1.55f + 3.5f * density, paint);
            // Name label with dark halo.
            String name = p.name == null || p.name.isEmpty()
                    ? Proto.nodeIdHex(p.num) : p.name;
            if (name.length() > 22) name = name.substring(0, 21) + "…";
            paint.setTextSize(12 * density);
            float tw = paint.measureText(name);
            float labelY = xy[1] + 16 * density;
            paint.setColor(Color.argb(190, 9, 13, 18));
            RectF bg = new RectF(xy[0] - tw / 2 - 6 * density, labelY - 13 * density,
                    xy[0] + tw / 2 + 6 * density, labelY + 4 * density);
            canvas.drawRoundRect(bg, 7 * density, 7 * density, paint);
            paint.setColor(Color.WHITE);
            canvas.drawText(name, xy[0], labelY, paint);
            paint.setFakeBoldText(false);
        }
    }

    private void drawAttribution(Canvas canvas) {
        paint.setStyle(Paint.Style.FILL);
        paint.setTextAlign(Paint.Align.RIGHT);
        paint.setTextSize(10 * density);
        String text = "© OpenStreetMap contributors";
        float tw = paint.measureText(text);
        paint.setColor(Color.argb(170, 9, 13, 18));
        canvas.drawRect(getWidth() - tw - 12 * density,
                getHeight() - 20 * density, getWidth(), getHeight(), paint);
        paint.setColor(Color.rgb(220, 228, 235));
        canvas.drawText(text, getWidth() - 6 * density,
                getHeight() - 7 * density, paint);
    }

    // ---- tile cache: memory -> disk -> HTTPS (OSM) ----
    private Bitmap tile(int z, int x, int y) {
        String key = z + "/" + x + "/" + y;
        synchronized (memoryCache) {
            Bitmap hit = memoryCache.get(key);
            if (hit != null) return hit;
        }
        File file = tileFile(z, x, y);
        if (file.exists()) {
            Bitmap bmp = BitmapFactory.decodeFile(file.getAbsolutePath());
            if (bmp != null) {
                synchronized (memoryCache) { memoryCache.put(key, bmp); }
                return bmp;
            }
        }
        if (!failed.contains(key) && inFlight.add(key)) {
            fetchPool.execute(new Runnable() {
                @Override public void run() { fetchTile(z, x, y, key, file); }
            });
        }
        return null;
    }

    private File tileFile(int z, int x, int y) {
        File dir = new File(getContext().getCacheDir(),
                "osm-tiles/" + z + "/" + x);
        return new File(dir, y + ".png");
    }

    private void fetchTile(int z, int x, int y, String key, File file) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://tile.openstreetmap.org/"
                    + z + "/" + x + "/" + y + ".png");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            // OSM tile policy: identify the app, cache, no bulk use.
            conn.setRequestProperty("User-Agent",
                    "MeshMessenger/1.24 (Android; node map)");
            if (conn.getResponseCode() != 200) {
                failed.add(key);
                return;
            }
            InputStream in = conn.getInputStream();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            byte[] bytes = out.toByteArray();
            Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bmp == null) {
                failed.add(key);
                return;
            }
            try {
                file.getParentFile().mkdirs();
                FileOutputStream fos = new FileOutputStream(file);
                fos.write(bytes);
                fos.close();
            } catch (Exception ignored) {
            }
            synchronized (memoryCache) { memoryCache.put(key, bmp); }
            ui.post(new Runnable() {
                @Override public void run() { invalidate(); }
            });
        } catch (Exception e) {
            failed.add(key);
            // Retry a failed tile on the next zoom/pan cycle, not
            // in a hot loop: clear failures after a minute.
            ui.postDelayed(new Runnable() {
                @Override public void run() { failed.remove(key); }
            }, 60000L);
        } finally {
            inFlight.remove(key);
            if (conn != null) conn.disconnect();
        }
    }
}
