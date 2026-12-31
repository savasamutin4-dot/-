package com.chesscheat

import android.app.*
import android.content.*
import android.content.res.AssetManager
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.view.View
import android.view.WindowManager
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import java.io.*

// ─────────────────────────── ACTIVITY ───────────────────────────
class MainActivity : AppCompatActivity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val btn = Button(this).apply { text = "СТАРТ" }
        setContentView(btn)
        btn.setOnClickListener {
            if (!android.provider.Settings.canDrawOverlays(this)) {
                startActivity(Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName"))); return@setOnClickListener
            }
            val mpm = getSystemService(MediaProjectionManager::class.java)
            startActivityForResult(mpm.createScreenCaptureIntent(), 1001)
        }
    }
    @Deprecated("dep")
    override fun onActivityResult(rq: Int, rc: Int, d: Intent?) {
        super.onActivityResult(rq, rc, d)
        if (rq == 1001 && rc == RESULT_OK && d != null)
            startForegroundService(Intent(this, OverlayService::class.java)
                .putExtra("code", rc).putExtra("data", d))
    }
}

// ─────────────────────────── BOARD DETECTOR ───────────────────────────
data class Board(val left: Int, val top: Int, val size: Int)

object BoardDetector {
    fun detect(bmp: Bitmap): Board? {
        val scale = 4
        val sw = bmp.width / scale; val sh = bmp.height / scale
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, false)
        val px = IntArray(sw * sh); small.getPixels(px, 0, sw, 0, 0, sw, sh)
        var bestScore = 0f; var best: Board? = null
        val minS = (minOf(bmp.width, bmp.height) * 0.40f / scale).toInt()
        val maxS = (minOf(bmp.width, bmp.height) * 0.95f / scale).toInt()
        for (side in minS..maxS step 8) {
            for (top in (sh * 0.05f).toInt()..(sh * 0.30f).toInt() step 6) {
                val left = (sw - side) / 2
                if (top + side > sh) continue
                val sc = score(px, sw, sh, left, top, side)
                if (sc > bestScore) { bestScore = sc; best = Board(left * scale, top * scale, side * scale) }
            }
            if (bestScore > 0.65f) break
        }
        return if (bestScore > 0.55f) best else null
    }

    private fun score(px: IntArray, sw: Int, sh: Int, left: Int, top: Int, side: Int): Float {
        val cell = side / 8f
        val avgs = FloatArray(64)
        for (r in 0 until 8) for (c in 0 until 8) {
            val cx = (left + c * cell + cell / 2).toInt()
            val cy = (top + r * cell + cell / 2).toInt()
            val rad = (cell * 0.3f).toInt().coerceAtLeast(1)
            var sum = 0f; var n = 0
            for (y in (cy - rad).coerceAtLeast(0)..(cy + rad).coerceAtMost(sh - 1))
                for (x in (cx - rad).coerceAtLeast(0)..(cx + rad).coerceAtMost(sw - 1)) {
                    val p = px[y * sw + x]
                    sum += 0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)
                    n++
                }
            avgs[r * 8 + c] = if (n > 0) sum / n else 0f
        }
        var lS = 0f; var dS = 0f
        for (i in avgs.indices) {
            val r = i / 8; val c = i % 8
            if ((r + c) % 2 == 0) lS += avgs[i] else dS += avgs[i]
        }
        val lA = lS / 32f; val dA = dS / 32f
        val contrast = kotlin.math.abs(lA - dA) / 255f
        var vL = 0f; var vD = 0f
        for (i in avgs.indices) {
            val r = i / 8; val c = i % 8
            val d = avgs[i] - if ((r + c) % 2 == 0) lA else dA
            if ((r + c) % 2 == 0) vL += d * d else vD += d * d
        }
        val homo = 1f - ((kotlin.math.sqrt(vL / 32f) + kotlin.math.sqrt(vD / 32f)) / 2f / 255f).coerceIn(0f, 1f)
        return contrast * 0.7f + homo * 0.3f
    }
}

// ─────────────────────────── PIECE RECOGNIZER ───────────────────────────
object PieceRecognizer {
    private val PIECES = listOf("wp","wn","wb","wr","wq","wk","bp","bn","bb","br","bq","bk")
    private var templates: Map<String, FloatArray>? = null
    private const val TS = 24

    private fun load(a: AssetManager): Map<String, FloatArray> {
        templates?.let { return it }
        val m = HashMap<String, FloatArray>()
        for (name in PIECES) {
            val bmp = a.open("templates/$name.png").use { BitmapFactory.decodeStream(it) }
            m[name] = edges(Bitmap.createScaledBitmap(bmp, TS, TS, true))
        }
        templates = m; return m
    }

    fun toFen(bmp: Bitmap, b: Board, a: AssetManager): String {
        val t = load(a)
        val cell = b.size / 8f
        val sb = StringBuilder()
        for (r in 0 until 8) {
            var empty = 0
            for (c in 0 until 8) {
                val x = (b.left + c * cell).toInt()
                val y = (b.top + r * cell).toInt()
                val cs = cell.toInt()
                val ins = (cs * 0.15f).toInt()
                val cw = cs - ins * 2
                val piece = if (cw < 8 || x + ins + cw > bmp.width || y + ins + cw > bmp.height) null
                else classify(Bitmap.createScaledBitmap(
                    Bitmap.createBitmap(bmp, x + ins, y + ins, cw, cw), TS, TS, true), t)
                if (piece == null) empty++
                else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(if (piece[0] == 'w') piece[1].uppercaseChar() else piece[1])
                }
            }
            if (empty > 0) sb.append(empty)
            if (r < 7) sb.append('/')
        }
        return sb.append(" w - - 0 1").toString()
    }

    private fun classify(crop: Bitmap, t: Map<String, FloatArray>): String? {
        val em = edges(crop)
        var s = 0f; for (v in em) s += v
        if (s / em.size * 10f < 1.2f) return null
        var best: String? = null; var bs = -1f
        for ((n, tm) in t) { val sim = corr(em, tm); if (sim > bs) { bs = sim; best = n } }
        return if (bs > 0.55f) best else null
    }

    private fun edges(src: Bitmap): FloatArray {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val g = FloatArray(w * h) { i ->
            val p = px[i]
            0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)
        }
        val out = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val gx = -g[(y-1)*w+x-1] - 2*g[y*w+x-1] - g[(y+1)*w+x-1]
                    + g[(y-1)*w+x+1] + 2*g[y*w+x+1] + g[(y+1)*w+x+1]
            val gy = -g[(y-1)*w+x-1] - 2*g[(y-1)*w+x] - g[(y-1)*w+x+1]
                    + g[(y+1)*w+x-1] + 2*g[(y+1)*w+x] + g[(y+1)*w+x+1]
            out[y * w + x] = (kotlin.math.sqrt(gx * gx + gy * gy) / 255f).coerceIn(0f, 1f)
        }
        return out
    }

    private fun corr(a: FloatArray, b: FloatArray): Float {
        var ma = 0f; var mb = 0f
        for (v in a) ma += v; for (v in b) mb += v
        ma /= a.size; mb /= b.size
        var num = 0f; var da = 0f; var db = 0f
        for (i in a.indices) {
            val xa = a[i] - ma; val xb = b[i] - mb
            num += xa * xb; da += xa * xa; db += xb * xb
        }
        return if (da < 1e-6f || db < 1e-6f) 0f else num / kotlin.math.sqrt(da * db)
    }
}

// ─────────────────────────── STOCKFISH ───────────────────────────
object Stockfish {
    private var proc: Process? = null
    private var r: BufferedReader? = null
    private var w: BufferedWriter? = null
    private var ok = false

    fun move(fen: String, ctx: Context): Pair<String, String>? {
        if (!init(ctx)) return null
        return try {
            w!!.write("position fen $fen\ngo movetime 400\n"); w!!.flush()
            while (true) {
                val line = r!!.readLine() ?: return null
                if (line.startsWith("bestmove")) {
                    val p = line.split(" ")
                    if (p.size >= 2 && p[1] != "(none)" && p[1].length >= 4)
                        return p[1].substring(0, 2) to p[1].substring(2, 4)
                    return null
                }
            }
            @Suppress("UNREACHABLE_CODE") null
        } catch (e: Exception) { null }
    }

    private fun init(ctx: Context): Boolean {
        if (ok && proc?.isAlive == true) return true
        return try {
            val out = File(ctx.filesDir, "sf")
            if (!out.exists() || out.length() == 0L)
                ctx.assets.open("stockfish").use { i -> FileOutputStream(out).use { i.copyTo(it) } }
            out.setExecutable(true)
            proc = ProcessBuilder(out.absolutePath).redirectErrorStream(true).start()
            w = BufferedWriter(OutputStreamWriter(proc!!.outputStream))
            r = BufferedReader(InputStreamReader(proc!!.inputStream))
            w!!.write("uci\n"); w!!.flush()
            var l = r!!.readLine(); while (l != null && l != "uciok") l = r!!.readLine()
            w!!.write("isready\n"); w!!.flush()
            l = r!!.readLine(); while (l != null && l != "readyok") l = r!!.readLine()
            ok = true; true
        } catch (e: Exception) { ok = false; false }
    }

    fun close() {
        try { w?.write("quit\n"); w?.flush() } catch (_: Exception) {}
        try { proc?.destroy() } catch (_: Exception) {}
        ok = false
    }
}

// ─────────────────────────── ARROW OVERLAY ───────────────────────────
class ArrowView(c: Context) : View(c) {
    private var from: String? = null
    private var to: String? = null
    private var board: Board? = null

    fun set(f: String, t: String, b: Board) { from = f; to = t; board = b; invalidate() }
    fun clear() { from = null; to = null; invalidate() }

    override fun onDraw(cv: Canvas) {
        super.onDraw(cv)
        val f = from ?: return; val t = to ?: return; val b = board ?: return
        val cell = b.size / 8f
        val (fx, fy) = sq(f, b, cell); val (tx, ty) = sq(t, b, cell)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CCFF2200")
            strokeWidth = cell * 0.28f; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
        }
        cv.drawLine(fx, fy, tx, ty, p)
        val a = Math.atan2((ty - fy).toDouble(), (tx - fx).toDouble())
        val hl = cell * 0.55
        val p1 = PointF((tx - hl * Math.cos(a - Math.PI / 6)).toFloat(), (ty - hl * Math.sin(a - Math.PI / 6)).toFloat())
        val p2 = PointF((tx - hl * Math.cos(a + Math.PI / 6)).toFloat(), (ty - hl * Math.sin(a + Math.PI / 6)).toFloat())
        p.style = Paint.Style.FILL
        cv.drawPath(Path().apply { moveTo(tx, ty); lineTo(p1.x, p1.y); lineTo(p2.x, p2.y); close() }, p)
        p.style = Paint.Style.STROKE
        cv.drawCircle(fx, fy, cell * 0.15f, p)
    }

    private fun sq(s: String, b: Board, c: Float): Pair<Float, Float> =
        (b.left + (s[0] - 'a') * c + c / 2) to (b.top + (7 - (s[1] - '1')) * c + c / 2)
}

// ─────────────────────────── SERVICE ───────────────────────────
class OverlayService : Service() {
    private lateinit var proj: MediaProjection
    private lateinit var wm: WindowManager
    private lateinit var arrow: ArrowView
    private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var job: Job? = null
    private var lastFen = ""

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, s: Int): Int {
        startForeground(1, notif())
        val code = i?.getIntExtra("code", 0) ?: return START_NOT_STICKY
        val data = i.getParcelableExtra<Intent>("data") ?: return START_NOT_STICKY
        proj = (getSystemService(MediaProjectionManager::class.java)).getMediaProjection(code, data)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        arrow = ArrowView(this)
        val dm = resources.displayMetrics
        wm.addView(arrow, WindowManager.LayoutParams(dm.widthPixels, dm.heightPixels,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT))
        reader = ImageReader.newInstance(dm.widthPixels, dm.heightPixels, PixelFormat.RGBA_8888, 2)
        vd = proj.createVirtualDisplay("cheat", dm.widthPixels, dm.heightPixels, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, null)
        loop()
        return START_STICKY
    }

    private fun notif(): Notification {
        val ch = NotificationChannel("c", "Cheat", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        return NotificationCompat.Builder(this, "c")
            .setContentTitle("Chess Cheat").setSmallIcon(android.R.drawable.ic_menu_view).build()
    }

    private fun loop() {
        job?.cancel()
        job = scope.launch {
            while (isActive) {
                val img = reader?.acquireLatestImage()
                if (img != null) {
                    try {
                        val bmp = toBmp(img)
                        val b = BoardDetector.detect(bmp)
                        if (b != null) {
                            val fen = PieceRecognizer.toFen(bmp, b, assets)
                            if (fen != lastFen) {
                                lastFen = fen
                                Stockfish.move(fen, applicationContext)?.let { (f, t) ->
                                    arrow.set(f, t, b)
                                }
                            }
                        } else { arrow.clear(); lastFen = "" }
                    } catch (_: Exception) {}
                    finally { img.close() }
                }
                delay(800)
            }
        }
    }

    private fun toBmp(img: android.media.Image): Bitmap {
        val pl = img.planes[0]
        val w = img.width; val h = img.height
        val pad = pl.rowStride - pl.pixelStride * w
        val tmp = Bitmap.createBitmap(w + pad / pl.pixelStride, h, Bitmap.Config.ARGB_8888)
        tmp.copyPixelsFromBuffer(pl.buffer)
        return Bitmap.createBitmap(tmp, 0, 0, w, h)
    }

    override fun onDestroy() {
        super.onDestroy()
        job?.cancel(); scope.cancel()
        try { wm.removeView(arrow) } catch (_: Exception) {}
        vd?.release(); reader?.close(); proj.stop(); Stockfish.close()
    }
}
