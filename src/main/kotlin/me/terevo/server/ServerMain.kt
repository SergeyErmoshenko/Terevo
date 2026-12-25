package me.terevo.server

import me.terevo.app.AppController
import me.terevo.persistence.SqliteProjectService
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID

fun main() {
    val controller = AppController(SqliteProjectService())
    val server = StateServer(controller)
    val token = UUID.randomUUID().toString()
    ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { socket ->
        Runtime.getRuntime().addShutdownHook(Thread { controller.close() })
        System.err.println("TEREVO_SERVER_READY ${socket.localPort} $token")
        watchUiProcess(controller)
        while (!socket.isClosed) {
            val client = socket.accept()
            Thread {
                client.use { connection ->
                    runCatching { HttpConnection(connection, token, server).serve() }
                        .onFailure { System.err.println("HTTP request failed: ${it.message}") }
                }
            }.start()
        }
    }
}

// The desktop app passes its pid; when that process dies - crash, installer force-kill, anything
// that bypasses graceful shutdown - the backend shuts down instead of outliving the UI and
// locking its files against an upgrade. Graceful quits stop us sooner via kill()/taskkill;
// this is the backstop. Worst case lag is one poll interval.
private fun watchUiProcess(controller: AppController) {
    val parentPid = System.getenv("TEREVO_PARENT_PID")?.toLongOrNull() ?: return
    Thread {
        while (ProcessHandle.of(parentPid).orElse(null)?.isAlive == true) {
            Thread.sleep(UI_PROCESS_POLL_MILLIS)
        }
        System.err.println("TEREVO_UI_PROCESS_GONE")
        controller.close()
        Runtime.getRuntime().halt(0)
    }.apply {
        isDaemon = true
        name = "terevo-ui-watchdog"
    }.start()
}

private const val UI_PROCESS_POLL_MILLIS = 2000L
