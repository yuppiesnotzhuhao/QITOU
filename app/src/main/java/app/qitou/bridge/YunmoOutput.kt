// SPDX-License-Identifier: AGPL-3.0-only
package app.qitou.bridge

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Yunmo (云魔) :8200 SoftAP projection transport, ported from MOTO-HUB.
 *
 * The default profile sends JPEG stills in map-nav mode: that is the path Ride MO actually uses
 * and the only one field-proven on the KOVE 625X (`KY_ADV_…`), whose dash reports 640x480 and
 * never paints H.264 frames. The H.264 branch is kept behind [InstrumentProjectionProfile.yunmoJpeg]
 * for dashes that do accept a stream.
 */
class YunmoOutput(
    private val profile: InstrumentProjectionProfile,
    private val pipeline: MiniVideoPipeline,
    private val route: MotoP2p.Route,
    private val log: (String) -> Unit,
    private val routeProvider: () -> MotoP2p.Route? = { route },
) {
    companion object {
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val DIM_TIMEOUT_MS = 5_000L
        private const val MAP_NAV_TIMEOUT_MS = 2_500L
        private const val MODE_REQUEST_ATTEMPTS = 3
        private const val SEND_WINDOW_TIMEOUT_MS = 2_000L
        private const val STOP_FRAME_WAIT_MS = 500L
        private const val RECONNECT_DELAY_MS = 1_500L
        private const val MAX_RECONNECT_DELAY_MS = 8_000L
        private const val JPEG_QUALITY = 60
        private const val JPEG_TICK_MS = 100L
        private const val JPEG_CAPTURE_MIN_INTERVAL_MS = 60L
        private const val ACK_LOG_INTERVAL = 20
        private val instanceLock = Any()
        @Volatile private var active: YunmoOutput? = null

        fun closeActive() {
            val previous = synchronized(instanceLock) { active.also { active = null } }
            previous?.shutdown(waitForWorker = true)
        }
    }

    private val running = AtomicBoolean(false)
    @Volatile private var worker: Thread? = null
    @Volatile private var session: Session? = null
    @Volatile private var jpegCapture: JpegCapture? = null
    @Volatile private var jpegSize: Pair<Int, Int>? = null
    @Volatile private var canvasConfigured = false
    @Volatile private var lastPublished = ""

    val isRunning: Boolean get() = running.get()

    fun start() {
        synchronized(instanceLock) {
            val previous = active
            if (previous !== this) previous?.shutdown(waitForWorker = true)
            if (!running.compareAndSet(false, true)) return
            active = this
        }
        worker = thread(name = "yunmo-output", isDaemon = true) { runOutput() }
    }

    fun stop() = shutdown(waitForWorker = Thread.currentThread() !== worker)

    private fun shutdown(waitForWorker: Boolean) {
        running.set(false)
        val current = session
        session = null
        current?.stopAndClose()
        synchronized(jpegLock) {
            jpegCapture?.stop()
            jpegCapture = null
            jpegSize = null
        }
        val currentWorker = worker
        currentWorker?.interrupt()
        if (waitForWorker && currentWorker != null &&
            currentWorker !== Thread.currentThread()
        ) {
            runCatching { currentWorker.join(1_500L) }
        }
        if (worker === currentWorker) worker = null
        synchronized(instanceLock) {
            if (active === this) active = null
        }
    }

    private val jpegLock = Any()

    private fun publish(text: String, stage: Stage) {
        if (lastPublished == text) return
        lastPublished = text
        MiniState.setPxc(text, stage)
        MiniState.update(text)
    }

    private fun runOutput() {
        var retryDelay = RECONNECT_DELAY_MS
        while (running.get()) {
            val currentRoute = routeProvider()
            if (currentRoute == null) {
                publish("${profile.label} · 等待车机网络", Stage.WAIT)
                sleep(retryDelay)
                continue
            }
            val created = Session(currentRoute, mapNavMode = profile.yunmoMapNav)
            session = created
            var disconnected = false
            try {
                created.connect()
                created.startReceiving()
                publish("${profile.label} · 正在协商画布", Stage.WAIT)
                // Order matters: the dash answers the size query only after it has been told
                // which display mode to enter (MOTO-HUB's captured handshake).
                created.sendDimQuery()
                created.beginMode()
                val report = created.awaitDimensions()
                val (width, height) = YunmoProtocol.encodeCanvas(
                    report,
                    profile.width,
                    profile.height,
                )
                created.canvasWidth = width
                created.canvasHeight = height
                log(
                    "[YUNMO] canvas ${width}x${height} " +
                        "(reported=${report?.let { "${it.reportedWidth}x${it.reportedHeight}" } ?: "none"})",
                )
                MiniState.setOutputSize(width, height, profile.label)
                if (profile.yunmoJpeg) {
                    ensureJpegCapture(width, height)
                    publish("${profile.label} · ${width}×${height} · JPEG 静帧投送中", Stage.OK)
                } else {
                    if (!canvasConfigured) {
                        pipeline.configureBikeCanvas(
                            width = width,
                            height = height,
                            fit = ScreenFit.FIT,
                            insets = CanvasInsets(),
                            fps = profile.fps,
                        )
                        pipeline.onBikeDataStart()
                        canvasConfigured = true
                    }
                    publish("${profile.label} · ${width}×${height} · H.264 投送中", Stage.OK)
                }
                retryDelay = RECONNECT_DELAY_MS

                if (profile.yunmoJpeg) {
                    while (running.get() && created.alive) Thread.sleep(100L)
                } else {
                    while (running.get() && created.alive) {
                        val encoded = pipeline.pollAccessUnit(50) ?: continue
                        created.offerAccessUnit(encoded.data)
                    }
                }
                if (running.get()) {
                    disconnected = true
                    publish("${profile.label} · 车机连接中断，正在重连", Stage.WAIT)
                }
            } catch (error: InterruptedException) {
                // Normal stop.
            } catch (error: Exception) {
                if (running.get()) {
                    disconnected = true
                    log("[YUNMO] failed: ${error.javaClass.simpleName}: ${error.message}")
                    publish("${profile.label} · ${describe(error)}", Stage.ERROR)
                }
            } finally {
                session = null
                created.close()
            }
            if (!running.get()) break
            if (disconnected) {
                sleep(retryDelay)
                retryDelay = minOf(retryDelay * 2, MAX_RECONNECT_DELAY_MS)
            }
        }
        publish("${profile.label} · 已停止", Stage.OFF)
    }

    private fun ensureJpegCapture(width: Int, height: Int) {
        synchronized(jpegLock) {
            val current = jpegSize
            if (current != null && current.first == width && current.second == height &&
                jpegCapture != null
            ) {
                return
            }
            jpegCapture?.stop()
            jpegCapture = null
            jpegSize = null
            if (!running.get()) return
            jpegCapture = JpegCapture(width, height).also {
                it.start()
                jpegSize = width to height
            }
        }
    }

    private fun describe(error: Exception): String = when (error) {
        is java.net.ConnectException -> "无法连接车机 8200 端口"
        is java.net.SocketTimeoutException -> "车机回应超时"
        is SocketException -> "车机网络连接中断"
        else -> "投送失败：${error.message ?: error.javaClass.simpleName}"
    }

    private fun sleep(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Captures the composited picture as latest-wins JPEG stills at the dash's canvas size. */
    private inner class JpegCapture(
        private val width: Int,
        private val height: Int,
    ) {
        private val thread = HandlerThread("yunmo-jpeg-capture").apply { start() }
        private val latest = AtomicReference<ByteArray?>(null)
        private val sender: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "yunmo-jpeg-send").apply { isDaemon = true }
            }
        private val frameId = AtomicInteger(0)
        private val running = AtomicBoolean(true)
        @Volatile private var lastCompressedAt = 0L
        @Volatile private var reader: ImageReader? = null
        @Volatile private var sentCount = 0
        @Volatile private var firstLogged = false

        fun start() {
            val source = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            source.setOnImageAvailableListener({ imageSource ->
                if (!running.get()) {
                    runCatching { imageSource.acquireLatestImage()?.close() }
                    return@setOnImageAvailableListener
                }
                val now = SystemClock.elapsedRealtime()
                val image = runCatching { imageSource.acquireLatestImage() }.getOrNull()
                    ?: return@setOnImageAvailableListener
                try {
                    if (now - lastCompressedAt < JPEG_CAPTURE_MIN_INTERVAL_MS) return@setOnImageAvailableListener
                    lastCompressedAt = now
                    val jpeg = imageToJpeg(image)
                    latest.set(jpeg)
                    if (!firstLogged) {
                        firstLogged = true
                        log("[YUNMO] first JPEG compressed ${jpeg.size}b")
                    }
                } catch (error: Exception) {
                    log("[YUNMO] JPEG capture failed: ${error.message}")
                } finally {
                    image.close()
                }
            }, Handler(thread.looper))
            reader = source
            pipeline.configureFrameSurface(width, height, source.surface)
            MiniState.updateEncoderCodec("Yunmo JPEG · ${width}×${height}")
            log("[YUNMO] JPEG capture ${width}x${height} quality=$JPEG_QUALITY tick=${JPEG_TICK_MS}ms")
            sender.scheduleAtFixedRate(
                { tick() },
                JPEG_TICK_MS,
                JPEG_TICK_MS,
                TimeUnit.MILLISECONDS,
            )
        }

        private fun tick() {
            if (!running.get()) return
            val jpeg = latest.get() ?: return
            val id = frameId.getAndIncrement()
            val accepted = session?.offerJpegFrame(jpeg, id) ?: false
            if (accepted && ++sentCount % 50 == 0) {
                log("[YUNMO] JPEG stills sent=$sentCount latestId=$id")
            }
        }

        private fun imageToJpeg(image: Image): ByteArray {
            val plane = image.planes.first()
            val buffer = plane.buffer.also { it.rewind() }
            require(plane.pixelStride == 4) { "unsupported RGBA pixel stride ${plane.pixelStride}" }
            val rowPixels = plane.rowStride / plane.pixelStride
            val padded = Bitmap.createBitmap(rowPixels, height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(buffer)
            val frame = if (rowPixels == width) {
                padded
            } else {
                Bitmap.createBitmap(padded, 0, 0, width, height).also { padded.recycle() }
            }
            return try {
                ByteArrayOutputStream(32 * 1024).use { output ->
                    check(frame.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
                        "JPEG compression failed"
                    }
                    output.toByteArray()
                }
            } finally {
                frame.recycle()
            }
        }

        fun stop() {
            running.set(false)
            sender.shutdownNow()
            val source = reader
            reader = null
            if (source != null) {
                pipeline.clearFrameSurface(source.surface) { runCatching { source.close() } }
            }
            thread.quitSafely()
        }
    }

    private class PendingStill(val jpeg: ByteArray, val id: Int)

    private inner class Session(
        private val link: MotoP2p.Route,
        private val mapNavMode: Boolean,
    ) {
        val alive: Boolean get() = sessionRunning.get()
        @Volatile var canvasWidth = 0
        @Volatile var canvasHeight = 0

        private val sessionRunning = AtomicBoolean(false)
        @Volatile private var socket: Socket? = null
        @Volatile private var output: OutputStream? = null
        private val frameId = AtomicInteger(0)
        private val firstFrameLogged = AtomicBoolean(false)
        private val firstAckLogged = AtomicBoolean(false)
        private var acksSeen = 0
        @Volatile private var lastAckedId = -1
        @Volatile private var lastOfferedStillId = -1
        @Volatile private var stillIdFloor = -1
        @Volatile private var unackedSinceAck = 0
        private val pendingStill = AtomicReference<PendingStill?>(null)
        @Volatile private var pendingDim: YunmoProtocol.DimensionReport? = null
        @Volatile private var mapNavConfirmed = false
        @Volatile private var simpleNaviActive = false
        @Volatile private var sentParameterSets = false
        private val ackLock = Object()
        private val dimLock = Object()
        private var receiveThread: Thread? = null
        private val loggedShapes = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        private val frameExecutor = ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue<Runnable>(1),
        ) { runnable: Runnable -> Thread(runnable, "YunmoVideo").apply { isDaemon = true } }

        fun connect() {
            val hosts = LinkedHashSet<String>().apply {
                add(YunmoProtocol.DEFAULT_HOST)
                link.remoteAddress.hostAddress?.let(::add)
            }
            var lastFailure: IOException? = null
            for (host in hosts) {
                try {
                    val created = link.network?.socketFactory?.createSocket() ?: Socket().also {
                        it.bind(InetSocketAddress(link.localAddress, 0))
                    }
                    created.connect(
                        InetSocketAddress(host, YunmoProtocol.DEFAULT_PORT),
                        CONNECT_TIMEOUT_MS,
                    )
                    created.tcpNoDelay = true
                    created.soTimeout = 0
                    socket = created
                    output = BufferedOutputStream(created.getOutputStream())
                    sessionRunning.set(true)
                    log(
                        "[YUNMO] TCP ${link.localAddress.hostAddress} → " +
                            "$host:${YunmoProtocol.DEFAULT_PORT}",
                    )
                    return
                } catch (error: IOException) {
                    lastFailure = error
                }
            }
            throw lastFailure ?: IOException("no Yunmo host available")
        }

        fun startReceiving() {
            val input = BufferedInputStream(socket!!.getInputStream())
            receiveThread = Thread({ receiveLoop(input) }, "YunmoRecv").apply {
                isDaemon = true
            }.also { it.start() }
        }

        fun sendDimQuery() {
            write(YunmoProtocol.dimQueryFrame())
            log("[YUNMO] dim query sent (B0 01 00 01)")
        }

        /**
         * Map-nav (A0{6}) is the OEM path: the dash confirms it with 0x33 and resets its frame
         * counter on that confirmation. Mirror (B0/A0{7}) is kept for non-KOVE dashes.
         */
        fun beginMode() {
            if (!mapNavMode) {
                YunmoProtocol.startMirrorFrames().forEach(::write)
                log("[YUNMO] mirror mode requested (B0/A0 cmd=7)")
                return
            }
            repeat(MODE_REQUEST_ATTEMPTS) { attempt ->
                if (mapNavConfirmed || !sessionRunning.get()) return@repeat
                write(YunmoProtocol.mapNaviFrame())
                log("[YUNMO] map-nav requested (A0 cmd=6) attempt ${attempt + 1}/$MODE_REQUEST_ATTEMPTS")
                awaitMapNav()
            }
            if (!mapNavConfirmed) {
                frameId.set(0)
                unackedSinceAck = 0
                log("[YUNMO] map-nav not confirmed after $MODE_REQUEST_ATTEMPTS attempts; streaming anyway")
            }
        }

        private fun awaitMapNav() {
            val deadline = System.currentTimeMillis() + MAP_NAV_TIMEOUT_MS
            synchronized(ackLock) {
                while (sessionRunning.get() && !mapNavConfirmed) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    try {
                        ackLock.wait(minOf(remaining, 100L))
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }

        fun awaitDimensions(): YunmoProtocol.DimensionReport? {
            val deadline = System.currentTimeMillis() + DIM_TIMEOUT_MS
            synchronized(dimLock) {
                while (sessionRunning.get() && pendingDim == null) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    try {
                        dimLock.wait(minOf(remaining, 100L))
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            return pendingDim
        }

        fun offerJpegFrame(jpeg: ByteArray, id: Int): Boolean {
            if (!sessionRunning.get()) return false
            // In SimpleNavi the dash draws its own arrows and discards whatever we push.
            if (simpleNaviActive) return true
            if (lastOfferedStillId == -1) stillIdFloor = id - 1
            if (YunmoProtocol.stillsInFlight(lastOfferedStillId, maxOf(lastAckedId, stillIdFloor)) >=
                YunmoProtocol.STILL_SEND_WINDOW
            ) {
                return false
            }
            val alreadyQueued = pendingStill.getAndSet(PendingStill(jpeg, id)) != null
            lastOfferedStillId = id
            if (alreadyQueued) return true
            return try {
                frameExecutor.execute { writePendingStill() }
                true
            } catch (_: RejectedExecutionException) {
                pendingStill.set(null)
                false
            }
        }

        private fun writePendingStill() {
            val still = pendingStill.getAndSet(null) ?: return
            if (!sessionRunning.get()) return
            try {
                write(YunmoProtocol.encodeJpegEx(still.jpeg, still.id))
                if (firstFrameLogged.compareAndSet(false, true)) {
                    log("[YUNMO] first JPEG still out ${still.jpeg.size}b id=${still.id}")
                }
            } catch (error: IOException) {
                log("[YUNMO] JPEG write failed: ${error.message}")
                sessionRunning.set(false)
            }
        }

        fun offerAccessUnit(annexB: ByteArray): Boolean {
            if (!sessionRunning.get()) return false
            return try {
                frameExecutor.execute { sendAccessUnit(annexB) }
                true
            } catch (_: RejectedExecutionException) {
                false
            }
        }

        private fun sendAccessUnit(annexB: ByteArray) {
            if (!sessionRunning.get()) return
            val nals = YunmoProtocol.splitAnnexB(annexB)
            val hasIdr = nals.any { it.type == YunmoProtocol.NAL_IDR }
            if (mapNavMode && hasIdr) {
                val sps = nals.firstOrNull { it.type == YunmoProtocol.NAL_SPS }
                val pps = nals.firstOrNull { it.type == YunmoProtocol.NAL_PPS }
                if (sps != null && pps != null) {
                    if (!waitForSendWindow() || !sessionRunning.get()) return
                    writeFrame(YunmoProtocol.toAnnexBFrame(sps))
                    writeFrame(YunmoProtocol.toAnnexBFrame(pps))
                    writeFrame(YunmoProtocol.stripLeadingSpsPps(annexB))
                    sentParameterSets = true
                    return
                }
                if (!sentParameterSets) return
            }
            if (!waitForSendWindow() || !sessionRunning.get()) return
            writeFrame(annexB)
        }

        private fun writeFrame(accessUnit: ByteArray) {
            val id = frameId.getAndIncrement()
            write(YunmoProtocol.encodeH264Ex(accessUnit, canvasWidth, canvasHeight, id))
            if (firstFrameLogged.compareAndSet(false, true)) {
                log("[YUNMO] first H264 frame ${accessUnit.size}b id=$id")
            }
        }

        private fun waitForSendWindow(): Boolean {
            val deadline = System.currentTimeMillis() + SEND_WINDOW_TIMEOUT_MS
            synchronized(ackLock) {
                while (sessionRunning.get()) {
                    val inFlight = if (mapNavMode) {
                        unackedSinceAck
                    } else {
                        frameId.get() - maxOf(lastAckedId, 0)
                    }
                    if (inFlight < YunmoProtocol.SEND_WINDOW) return true
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) return true
                    try {
                        ackLock.wait(minOf(remaining, 200L))
                    } catch (_: InterruptedException) {
                        return false
                    }
                }
            }
            return false
        }

        private fun receiveLoop(input: BufferedInputStream) {
            while (sessionRunning.get()) {
                val frame = try {
                    YunmoProtocol.readSimpleFrame(input)
                } catch (_: IOException) {
                    null
                }
                if (frame == null) {
                    if (sessionRunning.get()) {
                        log("[YUNMO] dash closed the connection")
                        sessionRunning.set(false)
                    }
                    return
                }
                when (frame.command) {
                    YunmoProtocol.CMD_OK_A, YunmoProtocol.CMD_OK_B -> {
                        val dimension = YunmoProtocol.parseOkDimension(frame.payload)
                        if (dimension != null && pendingDim == null) {
                            pendingDim = dimension
                            log(
                                "[YUNMO] dash reported " +
                                    "${dimension.reportedWidth}x${dimension.reportedHeight}",
                            )
                            synchronized(dimLock) { dimLock.notifyAll() }
                        } else if (frame.command == YunmoProtocol.CMD_OK_B && mapNavMode) {
                            confirmMapNav("0x33")
                        } else {
                            logUnrecognised(frame, "OK frame that is not a canvas report")
                        }
                    }
                    YunmoProtocol.CMD_DISPLAY -> {
                        when {
                            YunmoProtocol.isMapNaviConfirm(frame.payload) -> {
                                val resuming = simpleNaviActive
                                simpleNaviActive = false
                                confirmMapNav(if (resuming) "A0{6} resume" else "A0{6}")
                            }
                            YunmoProtocol.isSimpleNaviSwitch(frame.payload) -> {
                                if (!simpleNaviActive) {
                                    simpleNaviActive = true
                                    log("[YUNMO] dash switched to its own arrow guidance; stills paused")
                                }
                                synchronized(ackLock) { ackLock.notifyAll() }
                            }
                            else -> {
                                val acked = YunmoProtocol.parseAck(frame.payload)
                                if (acked != null) {
                                    lastAckedId = acked
                                    unackedSinceAck = 0
                                    acksSeen++
                                    if (firstAckLogged.compareAndSet(false, true)) {
                                        log("[YUNMO] first media ack frameId=$acked")
                                    } else if (acksSeen % ACK_LOG_INTERVAL == 0) {
                                        log("[YUNMO] media acks=$acksSeen latest frameId=$acked")
                                    }
                                    synchronized(ackLock) { ackLock.notifyAll() }
                                } else {
                                    logUnrecognised(frame, "display frame that is neither a mode nor an ack")
                                }
                            }
                        }
                    }
                    YunmoProtocol.CMD_ERR -> {
                        log("[YUNMO] dash error frame ${YunmoProtocol.hex(frame.payload)}")
                        sessionRunning.set(false)
                        synchronized(ackLock) { ackLock.notifyAll() }
                        synchronized(dimLock) { dimLock.notifyAll() }
                    }
                    else -> logUnrecognised(frame, "unknown command")
                }
            }
        }

        private fun confirmMapNav(source: String) {
            if (!mapNavConfirmed) {
                mapNavConfirmed = true
                frameId.set(0)
                lastOfferedStillId = -1
                lastAckedId = -1
                unackedSinceAck = 0
                log("[YUNMO] map-nav confirmed via $source; frame counter reset")
            }
            synchronized(ackLock) { ackLock.notifyAll() }
        }

        private fun logUnrecognised(frame: YunmoProtocol.SimpleFrame, why: String) {
            val shape = "unhandled-${frame.command}-${frame.payload.firstOrNull() ?: -1}"
            if (loggedShapes.add(shape)) {
                log(
                    "[YUNMO] unhandled frame ($why) cmd=0x${frame.command.toString(16)} " +
                        "len=${frame.payload.size} payload=[${YunmoProtocol.hex(frame.payload)}]",
                )
            }
        }

        private fun write(data: ByteArray) {
            val out = output ?: return
            synchronized(out) {
                out.write(data)
                out.flush()
            }
        }

        fun stopAndClose() {
            if (sessionRunning.get()) {
                val stop = Thread(
                    { YunmoProtocol.stopFrames().forEach { frame -> runCatching { write(frame) } } },
                    "YunmoStop",
                )
                stop.isDaemon = true
                stop.start()
                try {
                    stop.join(STOP_FRAME_WAIT_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            close()
        }

        fun close() {
            sessionRunning.set(false)
            synchronized(ackLock) { ackLock.notifyAll() }
            synchronized(dimLock) { dimLock.notifyAll() }
            receiveThread?.interrupt()
            frameExecutor.shutdownNow()
            pendingStill.set(null)
            runCatching { socket?.close() }
            socket = null
            output = null
        }
    }
}
