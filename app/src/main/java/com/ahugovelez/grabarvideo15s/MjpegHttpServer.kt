package com.ahugovelez.grabarvideo15s

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MjpegHttpServer(
    private val port: Int = 8080,
    private val latestJpegProvider: () -> ByteArray?
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    val lastError = AtomicReference<String?>(null)

    fun start() {
        if (running.getAndSet(true)) return
        executor.execute {
            try {
                val ss = ServerSocket(port)
                ss.reuseAddress = true
                serverSocket = ss
                while (running.get()) {
                    val client = ss.accept()
                    executor.execute { handleClient(client) }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    lastError.set(e.message)
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 10000
                val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                val requestLine = reader.readLine() ?: return
                var line: String?
                while (reader.readLine().also { line = it } != null && line!!.isNotEmpty()) {
                }

                val path = requestLine.split(" ").getOrNull(1) ?: "/"
                val out = BufferedOutputStream(client.getOutputStream())

                when {
                    path.startsWith("/shot.jpg") -> serveSingleJpeg(out)
                    path.startsWith("/video") -> serveMjpegStream(out)
                    else -> serveIndexHtml(out)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun serveSingleJpeg(out: BufferedOutputStream) {
        val jpeg = latestJpegProvider()
        if (jpeg == null || jpeg.isEmpty()) {
            val msg = "Camera warming up...".toByteArray()
            val header = "HTTP/1.1 503 Service Unavailable\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Length: ${msg.size}\r\n" +
                "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
                "Connection: close\r\n\r\n"
            out.write(header.toByteArray())
            out.write(msg)
            out.flush()
            return
        }

        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: image/jpeg\r\n" +
            "Content-Length: ${jpeg.size}\r\n" +
            "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n" +
            "Pragma: no-cache\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray())
        out.write(jpeg)
        out.flush()
    }

    private fun serveMjpegStream(out: BufferedOutputStream) {
        val boundary = "frameboundary"
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
            "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray())
        out.flush()

        while (running.get()) {
            val jpeg = latestJpegProvider()
            if (jpeg != null && jpeg.isNotEmpty()) {
                val partHeader = "--$boundary\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: ${jpeg.size}\r\n\r\n"
                out.write(partHeader.toByteArray())
                out.write(jpeg)
                out.write("\r\n".toByteArray())
                out.flush()
            }
            Thread.sleep(100)
        }
    }

    private fun serveIndexHtml(out: BufferedOutputStream) {
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>Grabar Video 15s - Live</title>
              <style>
                body{background:#141419;color:#eee;font-family:sans-serif;text-align:center;margin:0;padding:16px}
                h2{color:#FF692E;margin-bottom:8px}
                img{max-width:100%;border:2px solid #FF692E;border-radius:8px}
                a{color:#4CE0B3;text-decoration:none;margin:0 10px}
              </style>
            </head>
            <body>
              <h2>Grabar Video 15s - Vista en Vivo</h2>
              <p><a href="/shot.jpg" target="_blank">/shot.jpg (JPG fijo)</a> | <a href="/video" target="_blank">/video (MJPEG)</a></p>
              <img id="cam" src="/shot.jpg" alt="Live"/>
              <script>
                const img = document.getElementById('cam');
                setInterval(() => {
                  img.src = '/shot.jpg?t=' + Date.now();
                }, 250);
              </script>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${html.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray())
        out.write(html)
        out.flush()
    }
}
