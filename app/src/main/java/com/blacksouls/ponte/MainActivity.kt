package com.blacksouls.ponte

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    private lateinit var txtEstado: TextView
    private lateinit var txtPasta: TextView
    private lateinit var btnPermissao: Button
    private lateinit var btnBateria: Button
    private lateinit var btnLigar: Button
    private lateinit var txtLog: TextView
    private lateinit var scrollLog: ScrollView
    private lateinit var campoChat: EditText

    private val prefs by lazy { getSharedPreferences("config", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        montarTela()
        pedirNotificacoes()
    }

    override fun onResume() {
        super.onResume()
        Registro.ouvinte = { linha -> adicionarLog(linha) }
        Registro.mudouEstado = { atualizar() }
        txtLog.text = Registro.todas().joinToString("\n")
        rolarLog()
        atualizar()
    }

    override fun onPause() {
        super.onPause()
        Registro.ouvinte = null
        Registro.mudouEstado = null
    }

    // ------------------------------------------------------------------
    //  Tela (feita em código, sem XML)
    // ------------------------------------------------------------------
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun montarTela() {
        val raiz = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(12))
            setBackgroundColor(Color.parseColor("#141018"))
        }

        raiz.addView(TextView(this).apply {
            text = "Black Souls Online"
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F2E6FF"))
        })

        txtEstado = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.parseColor("#C9B6E4"))
            setPadding(0, dp(4), 0, dp(12))
        }
        raiz.addView(txtEstado)

        txtPasta = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#B0A4BF"))
        }
        raiz.addView(txtPasta)

        val linhaBotoes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        linhaBotoes.addView(botao("Procurar jogo") { procurarPasta() }, peso())
        btnPermissao = botao("Dar permissão") { pedirPermissaoArquivos() }
        linhaBotoes.addView(btnPermissao, peso())
        raiz.addView(linhaBotoes)

        btnBateria = botao("Não deixar o celular fechar o app") { pedirSemLimiteBateria() }
        raiz.addView(btnBateria)

        btnLigar = botao("LIGAR PONTE") { alternarPonte() }.apply {
            textSize = 18f
            setPadding(0, dp(14), 0, dp(14))
        }
        raiz.addView(btnLigar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8); bottomMargin = dp(8) })

        txtLog = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E6E0EE"))
            setTextIsSelectable(true)
        }
        scrollLog = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0910"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(txtLog)
        }
        raiz.addView(scrollLog, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val linhaChat = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        campoChat = EditText(this).apply {
            hint = "Mensagem do chat"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8C8299"))
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, acao, _ ->
                if (acao == EditorInfo.IME_ACTION_SEND) { enviarChat(); true } else false
            }
        }
        linhaChat.addView(campoChat, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        linhaChat.addView(botao("Enviar") { enviarChat() })
        raiz.addView(linhaChat)

        setContentView(raiz)
    }

    private fun botao(texto: String, acao: () -> Unit): Button =
        Button(this).apply {
            text = texto
            isAllCaps = false
            setOnClickListener { acao() }
        }

    private fun peso() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

    private fun adicionarLog(linha: String) {
        if (txtLog.text.isEmpty()) txtLog.text = linha else txtLog.append("\n" + linha)
        rolarLog()
    }

    private fun rolarLog() {
        scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
    }

    private fun atualizar() {
        val p = PonteService.ponte
        val pasta = prefs.getString("pasta", null)
        txtPasta.text = if (pasta == null) "Pasta do jogo: (ainda não escolhida)" else "Pasta do jogo:\n$pasta"
        if (p != null && p.isRunning()) {
            txtEstado.text = "● " + p.resumo
            btnLigar.text = "DESLIGAR PONTE"
        } else {
            txtEstado.text = "○ Desligada"
            btnLigar.text = "LIGAR PONTE"
        }
        btnPermissao.visibility = if (temPermissaoArquivos()) View.GONE else View.VISIBLE
        btnBateria.visibility = if (semLimiteBateria()) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------
    //  Ações
    // ------------------------------------------------------------------
    private fun alternarPonte() {
        val p = PonteService.ponte
        if (p != null && p.isRunning()) {
            startService(Intent(this, PonteService::class.java).setAction(PonteService.ACAO_PARAR))
            return
        }
        if (!temPermissaoArquivos()) {
            Toast.makeText(this, "Primeiro toque em \"Dar permissão\".", Toast.LENGTH_LONG).show()
            return
        }
        val pasta = prefs.getString("pasta", null)
        if (pasta == null || !File(pasta, "OnlineMod").isDirectory) {
            Toast.makeText(this, "Primeiro toque em \"Procurar jogo\".", Toast.LENGTH_LONG).show()
            return
        }
        val i = Intent(this, PonteService::class.java).putExtra(PonteService.EXTRA_PASTA, pasta)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun enviarChat() {
        val texto = campoChat.text.toString().trim()
        if (texto.isEmpty()) return
        val p = PonteService.ponte
        if (p == null || !p.sendChat(texto)) {
            Toast.makeText(this, "Ainda não está conectado ao jogo.", Toast.LENGTH_SHORT).show()
            return
        }
        campoChat.setText("")
    }

    private fun procurarPasta() {
        if (!temPermissaoArquivos()) {
            Toast.makeText(this, "Primeiro toque em \"Dar permissão\".", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "Procurando o jogo...", Toast.LENGTH_SHORT).show()
        Thread {
            val raiz = Environment.getExternalStorageDirectory()
            val achados = try { Ponte.procurarJogos(raiz) } catch (e: Exception) { emptyList() }
            runOnUiThread { mostrarAchados(achados) }
        }.start()
    }

    private fun mostrarAchados(achados: List<File>) {
        if (achados.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Não achei o jogo")
                .setMessage("Não encontrei nenhuma pasta com Game.ini e OnlineMod juntos. Confira se o jogo foi extraído do zip.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val raiz = Environment.getExternalStorageDirectory().absolutePath
        val nomes = achados.map { it.absolutePath.removePrefix(raiz).ifEmpty { "/" } }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Qual é a pasta do jogo?")
            .setItems(nomes) { _, i ->
                prefs.edit().putString("pasta", achados[i].absolutePath).apply()
                atualizar()
            }
            .show()
    }

    // ------------------------------------------------------------------
    //  Permissões
    // ------------------------------------------------------------------
    private fun temPermissaoArquivos(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    private fun pedirPermissaoArquivos() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                        .setData(Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1
            )
        }
    }

    private fun pedirNotificacoes() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    private fun semLimiteBateria(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun pedirSemLimiteBateria() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        atualizar()
    }
}
