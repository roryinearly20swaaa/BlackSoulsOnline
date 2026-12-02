package com.blacksouls.ponte

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.random.Random

/**
 * A ponte: faz o mesmo trabalho do StartClient.bat / ponte.js.
 * O jogo escreve mensagens em c2s.txt, a ponte manda para o servidor
 * e escreve as respostas em s2c.txt e o estado em status.txt.
 */
class Ponte(private val gameDir: File, private val log: (String) -> Unit) {

    private val modDir = File(gameDir, "OnlineMod")
    private val ipcDir = File(modDir, "Server/ipc")
    private val fStatus = File(ipcDir, "status.txt")
    private val fStop = File(ipcDir, "stop.flag")
    private val fC2S = File(ipcDir, "c2s.txt")
    private val fS2C = File(ipcDir, "s2c.txt")
    private val fPid = File(ipcDir, "game.pid")

    @Volatile private var running = false
    @Volatile private var session: Sessao? = null
    private var watcher: Thread? = null

    /** Texto curto para mostrar na tela e na notificação. */
    @Volatile var resumo: String = "Desligada"
        private set

    fun start(): Boolean {
        if (!modDir.isDirectory) {
            log("Não achei a pasta OnlineMod em: ${gameDir.absolutePath}")
            return false
        }
        if (running) return true
        running = true
        ipcDir.mkdirs()
        val cfg = readConfig().second
        log("==============================")
        log("Ponte ligada!")
        log("Jogo: ${gameDir.absolutePath}")
        log("Servidor: ${cfg["IP"] ?: "127.0.0.1"}:${cfg["PORT"] ?: DEFAULT_PORT}")
        log("Agora abra o JoiPlay e vá em Online > Conectar.")
        log("==============================")
        resumo = "Esperando o jogo conectar"
        watcher = Thread({ watchLoop() }, "ponte-watch").apply { isDaemon = true; start() }
        return true
    }

    fun stop() {
        running = false
        session?.end("closed")
        session = null
        watcher?.interrupt()
        watcher = null
        resumo = "Desligada"
    }

    fun isRunning(): Boolean = running

    fun sendChat(text: String): Boolean {
        val s = session ?: return false
        if (!s.connected || s.closed) return false
        return try {
            s.send(JSONObject().put("type", "chat").put("text", text.take(200)).toString())
            true
        } catch (e: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------
    //  Espera o jogo apertar "Conectar"
    //  (ao conectar, o jogo apaga o status.txt e cria um game.pid novo)
    // ------------------------------------------------------------------
    private fun watchLoop() {
        var lastPid = fPid.lastModified()
        var idleWritten = false
        while (running) {
            val s = session
            if (s == null || s.closed) {
                if (s != null) {
                    session = null
                    idleWritten = true
                    lastPid = fPid.lastModified()
                    resumo = "Esperando o jogo conectar"
                    log("Esperando o jogo pedir uma nova conexão...")
                }
                val pidM = fPid.lastModified()
                val pidChanged = pidM != 0L && pidM != lastPid
                val statusGone = idleWritten && !fStatus.exists()
                if (pidChanged || statusGone) {
                    lastPid = pidM
                    fStop.delete()
                    val nova = Sessao()
                    session = nova
                    Thread({ nova.run() }, "ponte-sessao").apply { isDaemon = true; start() }
                } else if (!idleWritten) {
                    writeStatus(linkedMapOf("state" to "idle"))
                    idleWritten = true
                }
            }
            try {
                Thread.sleep(200)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    // ------------------------------------------------------------------
    //  Uma conexão com o servidor
    // ------------------------------------------------------------------
    private inner class Sessao {
        private val host: String
        private val port: Int
        private val name: String
        private val playerId: String
        private var sock: Socket? = null
        private var out: OutputStream? = null
        private val outLock = Any()
        @Volatile var connected = false
        @Volatile var closed = false
        private var c2sOffset = 0L
        private var myId = ""
        private var players = 0

        init {
            val (path, cfg) = readConfig()
            host = (cfg["IP"] ?: "").trim().ifEmpty { "127.0.0.1" }
            port = cfg["PORT"]?.trim()?.toIntOrNull() ?: DEFAULT_PORT
            name = (cfg["NAME"] ?: "").trim().ifEmpty { "Jugador" }
            playerId = ensurePlayerId(path, cfg)
        }

        private fun status(state: String, error: String? = null) {
            val m = linkedMapOf(
                "state" to state,
                "server" to "$host:$port",
                "players" to players.toString()
            )
            if (myId.isNotEmpty()) m["id"] = myId
            if (error != null) m["error"] = error
            writeStatus(m)
        }

        fun send(line: String) {
            val o = out ?: return
            val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
            synchronized(outLock) {
                o.write(bytes)
                o.flush()
            }
        }

        private fun sendRaw(line: ByteArray) {
            val o = out ?: return
            synchronized(outLock) {
                o.write(line)
                o.write('\n'.code)
                o.flush()
            }
        }

        fun run() {
            log("Conectando em $host:$port como \"$name\"...")
            resumo = "Conectando..."
            status("connecting")
            var attempts = 0
            while (!closed && !connected) {
                if (fStop.exists()) {
                    fStop.delete()
                    log("O jogo pediu para desconectar.")
                    end("closed")
                    return
                }
                attempts++
                try {
                    val s = Socket()
                    s.connect(InetSocketAddress(host, port), 5000)
                    s.tcpNoDelay = true
                    s.soTimeout = 50
                    sock = s
                    out = s.getOutputStream()
                    connected = true
                } catch (e: Exception) {
                    log("Servidor não respondeu (${e.message}). Tentativa $attempts/$MAX_ATTEMPTS")
                    if (attempts >= MAX_ATTEMPTS) {
                        log("Desisti. Confira o ZeroTier, o IP no Config.txt e se o servidor está aberto.")
                        end("error", "sem resposta de $host:$port")
                        return
                    }
                    status("connecting")
                    try { Thread.sleep(RETRY_MS) } catch (ie: InterruptedException) { }
                }
            }
            if (closed) return

            log("Conectado ao servidor!")
            resumo = "Conectado"
            try {
                send(JSONObject().put("type", "hello").put("name", name).put("player_id", playerId).toString())
            } catch (e: Exception) {
                log("Erro ao se apresentar: ${e.message}")
                end("closed")
                return
            }
            status("connected")

            val input = sock!!.getInputStream()
            val buf = ByteArray(65536)
            val pending = ByteArrayOutputStream()
            while (!closed) {
                if (fStop.exists()) {
                    fStop.delete()
                    log("O jogo pediu para desconectar.")
                    end("closed")
                    return
                }
                try {
                    val n = try {
                        input.read(buf)
                    } catch (e: SocketTimeoutException) {
                        0
                    }
                    if (n < 0) {
                        log("A conexão com o servidor foi fechada.")
                        end("closed")
                        return
                    }
                    if (n > 0) {
                        pending.write(buf, 0, n)
                        var data = pending.toByteArray()
                        var start = 0
                        for (i in data.indices) {
                            if (data[i] == '\n'.code.toByte()) {
                                val line = data.copyOfRange(start, i)
                                start = i + 1
                                handleServerLine(line)
                            }
                        }
                        pending.reset()
                        if (start < data.size) pending.write(data, start, data.size - start)
                    }
                    pumpC2S()
                } catch (e: Exception) {
                    if (!closed) {
                        log("Erro na conexão: ${e.message}")
                        end("closed")
                    }
                    return
                }
            }
        }

        private fun handleServerLine(raw: ByteArray) {
            var line = raw
            if (line.isNotEmpty() && line[line.size - 1] == '\r'.code.toByte()) {
                line = line.copyOfRange(0, line.size - 1)
            }
            val text = String(line, Charsets.UTF_8).trim()
            if (text.isEmpty()) return
            try {
                val msg = JSONObject(text)
                when (msg.optString("type")) {
                    "welcome" -> {
                        val id = when {
                            msg.has("id") -> msg.get("id").toString()
                            msg.has("player_id") -> msg.get("player_id").toString()
                            else -> myId
                        }
                        myId = id
                        players = countPlayers(msg.opt("players"), players)
                        log("Entrou no jogo! Jogadores online: $players")
                        resumo = "Conectado ($players jogadores)"
                        status("connected")
                    }
                    "players", "roster" -> {
                        players = countPlayers(msg.opt("players") ?: msg.opt("list") ?: msg.opt("roster"), players)
                        resumo = "Conectado ($players jogadores)"
                        status("connected")
                    }
                    "connect_rejected" -> log("O servidor recusou a conexão. Motivo: ${msg.optString("reason")}")
                    "chat" -> {
                        val t = msg.optString("text")
                        if (t.isNotEmpty()) {
                            val nm = msg.optString("name")
                            log("💬 " + (if (nm.isNotEmpty()) "$nm: " else "") + t)
                        }
                    }
                }
            } catch (e: Exception) {
                // linha que não é JSON: só repassa para o jogo
            }
            try {
                FileOutputStream(fS2C, true).use { it.write(line); it.write('\n'.code) }
            } catch (e: Exception) {
                log("Erro ao escrever s2c.txt: ${e.message}")
            }
        }

        private fun pumpC2S() {
            if (!fC2S.exists()) return
            val size = fC2S.length()
            if (size < c2sOffset) c2sOffset = 0
            if (size == c2sOffset) return
            val len = (size - c2sOffset).toInt()
            val data = ByteArray(len)
            RandomAccessFile(fC2S, "r").use { raf ->
                raf.seek(c2sOffset)
                raf.readFully(data)
            }
            var cut = -1
            for (i in data.indices.reversed()) {
                if (data[i] == '\n'.code.toByte()) { cut = i; break }
            }
            if (cut < 0) return
            c2sOffset += (cut + 1)
            var start = 0
            for (i in 0..cut) {
                if (data[i] == '\n'.code.toByte()) {
                    var chunk = data.copyOfRange(start, i)
                    start = i + 1
                    if (chunk.isNotEmpty() && chunk[chunk.size - 1] == '\r'.code.toByte()) {
                        chunk = chunk.copyOfRange(0, chunk.size - 1)
                    }
                    if (String(chunk, Charsets.UTF_8).isNotBlank()) sendRaw(chunk)
                }
            }
        }

        fun end(state: String, error: String? = null) {
            if (closed) return
            closed = true
            connected = false
            try { sock?.close() } catch (e: Exception) { }
            status(state, error)
            resumo = "Esperando o jogo conectar"
        }
    }

    // ------------------------------------------------------------------
    //  Arquivos
    // ------------------------------------------------------------------
    private fun findConfig(): File {
        var best: File? = null
        var bestDepth = Int.MAX_VALUE
        fun walk(dir: File, depth: Int) {
            val items = dir.listFiles() ?: return
            for (f in items) {
                if (f.isDirectory) {
                    val n = f.name.lowercase()
                    if (n == "graphics" || n == "ipc") continue
                    walk(f, depth + 1)
                } else if (f.name.equals("config.txt", ignoreCase = true) && depth < bestDepth) {
                    best = f
                    bestDepth = depth
                }
            }
        }
        walk(modDir, 0)
        return best ?: File(modDir, "Config.txt")
    }

    private fun readConfig(): Pair<File, MutableMap<String, String>> {
        val file = findConfig()
        val cfg = mutableMapOf<String, String>()
        try {
            file.readText(Charsets.UTF_8).removePrefix("﻿").lines().forEach { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEach
                val i = line.indexOf('=')
                if (i <= 0) return@forEach
                cfg[line.substring(0, i).trim().uppercase()] = line.substring(i + 1).trim()
            }
        } catch (e: Exception) {
            log("Aviso: não consegui ler ${file.absolutePath}")
        }
        return Pair(file, cfg)
    }

    private fun ensurePlayerId(file: File, cfg: MutableMap<String, String>): String {
        val atual = cfg["PLAYER_ID"]?.trim().orEmpty()
        if (atual.isNotEmpty()) return atual
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val id = "P" + (1..12).map { chars[Random.nextInt(chars.length)] }.joinToString("")
        try {
            file.appendText("\nPLAYER_ID=$id\n", Charsets.UTF_8)
            log("Criei um Player ID novo: $id")
        } catch (e: Exception) {
            log("Aviso: não consegui salvar o Player ID no Config.txt")
        }
        cfg["PLAYER_ID"] = id
        return id
    }

    private fun writeStatus(fields: Map<String, String>) {
        try {
            ipcDir.mkdirs()
            val txt = fields.entries.joinToString("\n") { (k, v) ->
                "$k=" + v.replace("\r", " ").replace("\n", " ")
            } + "\n"
            fStatus.writeText(txt, Charsets.UTF_8)
        } catch (e: Exception) {
            log("Erro ao escrever status.txt: ${e.message}")
        }
    }

    private fun countPlayers(v: Any?, fallback: Int): Int = when (v) {
        is JSONArray -> v.length()
        is JSONObject -> v.length()
        is Int -> v
        is String -> v.toIntOrNull() ?: fallback
        else -> fallback
    }

    companion object {
        const val DEFAULT_PORT = 7777
        const val RETRY_MS = 3000L
        const val MAX_ATTEMPTS = 20

        /** Procura pastas de jogo (com OnlineMod e Game.ini) no armazenamento. */
        fun procurarJogos(raiz: File, maxProf: Int = 5): List<File> {
            val achados = mutableListOf<File>()
            fun walk(dir: File, prof: Int) {
                if (prof > maxProf) return
                val itens = dir.listFiles() ?: return
                val nomes = itens.map { it.name.lowercase() }.toSet()
                if ("onlinemod" in nomes && "game.ini" in nomes) {
                    achados.add(dir)
                    return
                }
                for (f in itens) {
                    if (!f.isDirectory) continue
                    val n = f.name
                    if (n.startsWith(".") || n.equals("Android", ignoreCase = true)) continue
                    walk(f, prof + 1)
                }
            }
            walk(raiz, 0)
            return achados
        }
    }
}
