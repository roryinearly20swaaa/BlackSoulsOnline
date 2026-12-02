package com.blacksouls.ponte

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Guarda as mensagens da ponte para a tela mostrar. */
object Registro {
    private val linhas = ArrayDeque<String>()
    private val main = Handler(Looper.getMainLooper())
    var ouvinte: ((String) -> Unit)? = null
    var mudouEstado: (() -> Unit)? = null

    @Synchronized
    fun todas(): List<String> = linhas.toList()

    fun add(texto: String) {
        val hora = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val linha = "[$hora] $texto"
        synchronized(this) {
            linhas.addLast(linha)
            while (linhas.size > 300) linhas.removeFirst()
        }
        main.post { ouvinte?.invoke(linha) }
    }

    fun avisarEstado() {
        main.post { mudouEstado?.invoke() }
    }
}

/** Serviço que mantém a ponte rodando com uma notificação fixa. */
class PonteService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private var ultimoResumo = ""

    private val atualizador = object : Runnable {
        override fun run() {
            val p = ponte
            if (p != null) {
                if (p.resumo != ultimoResumo) {
                    ultimoResumo = p.resumo
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIF_ID, montarNotificacao(p.resumo))
                    Registro.avisarEstado()
                }
                handler.postDelayed(this, 1000)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACAO_PARAR) {
            parar()
            return START_NOT_STICKY
        }
        val pasta = intent?.getStringExtra(EXTRA_PASTA)
        if (pasta.isNullOrEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        criarCanal()
        val notif = montarNotificacao("Ligando...")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        if (ponte == null) {
            val nova = Ponte(File(pasta)) { Registro.add(it) }
            if (nova.start()) {
                ponte = nova
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BlackSoulsOnline:ponte").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L) // no máximo 6 horas
                }
                handler.post(atualizador)
            } else {
                parar()
                return START_NOT_STICKY
            }
        }
        Registro.avisarEstado()
        return START_STICKY
    }

    private fun parar() {
        ponte?.stop()
        ponte = null
        handler.removeCallbacks(atualizador)
        try { wakeLock?.release() } catch (e: Exception) { }
        wakeLock = null
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
        Registro.add("Ponte desligada.")
        Registro.avisarEstado()
    }

    override fun onDestroy() {
        ponte?.stop()
        ponte = null
        handler.removeCallbacks(atualizador)
        try { wakeLock?.release() } catch (e: Exception) { }
        super.onDestroy()
    }

    private fun criarCanal() {
        if (Build.VERSION.SDK_INT >= 26) {
            val canal = NotificationChannel(CANAL, "Ponte", NotificationManager.IMPORTANCE_LOW)
            canal.description = "Mostra quando a ponte está ligada"
            getSystemService(NotificationManager::class.java).createNotificationChannel(canal)
        }
    }

    private fun montarNotificacao(texto: String): Notification {
        val abrir = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pararIntent = Intent(this, PonteService::class.java).setAction(ACAO_PARAR)
        val pararPi = PendingIntent.getService(
            this, 1, pararIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = novoBuilder()
        return b.setContentTitle("Black Souls Online")
            .setContentText(texto)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(abrir)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Desligar", pararPi).build())
            .build()
    }

    @Suppress("DEPRECATION")
    private fun novoBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CANAL) else Notification.Builder(this)

    companion object {
        const val CANAL = "ponte"
        const val NOTIF_ID = 7777
        const val EXTRA_PASTA = "pasta"
        const val ACAO_PARAR = "parar"

        @Volatile var ponte: Ponte? = null
            private set
    }
}
