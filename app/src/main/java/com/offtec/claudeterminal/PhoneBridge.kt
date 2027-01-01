package com.offtec.claudeterminal

import android.app.*
import android.content.*
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.*
import android.speech.tts.TextToSpeech
import com.offtec.claudeterminal.core.ConfinedFs
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Ponte entre o Linux e o celular. O comando `celular` grava um pedido em
 * /root/.celular/in (arquivo privado do app, sem porta de rede) e o app responde
 * em /root/.celular/out. Acoes sensiveis so rodam com o toque do usuario.
 */
object PhoneBridge {
    @Volatile var activity: Activity? = null
    private var started = false
    private var tts: TextToSpeech? = null

    private val SCRIPT = """#!/bin/sh
[ -n "${'$'}1" ] || set -- ajuda
d=/root/.celular
mkdir -p ${'$'}d/in ${'$'}d/out
id="${'$'}(date +%s)-${'$'}${'$'}"
{ echo "${'$'}1"; shift; printf '%s' "${'$'}*"; } > ${'$'}d/${'$'}id.tmp
mv ${'$'}d/${'$'}id.tmp ${'$'}d/in/${'$'}id
n=0
while [ ! -f ${'$'}d/out/${'$'}id ]; do
  sleep 0.3; n=${'$'}((n+1))
  [ ${'$'}n -lt 220 ] || { rm -f ${'$'}d/in/${'$'}id; echo "sem resposta do app" >&2; exit 1; }
done
r=0; [ "${'$'}(head -n1 ${'$'}d/out/${'$'}id)" = ok ] || r=1
tail -n +2 ${'$'}d/out/${'$'}id
rm -f ${'$'}d/out/${'$'}id
exit ${'$'}r
"""

    private const val HELP = """celular notificar TEXTO
celular falar TEXTO
celular vibrar
celular lanterna ligar|desligar
celular bateria
celular copiar TEXTO
celular colar          (pede confirmacao)
celular apps           (lista apps instalados)
celular abrir PACOTE   (pede confirmacao)
celular link URL       (pede confirmacao)
celular compartilhar TEXTO  (pede confirmacao)"""

    @Synchronized fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        Thread {
            val root = File(app.filesDir, "rootfs")
            while (true) {
                runCatching { if (File(root, "usr/local/bin").isDirectory) { install(root); serve(app, root) } }
                Thread.sleep(500)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun install(root: File) {
        val script = File(root, "usr/local/bin/celular")
        if (!script.isFile) {
            ConfinedFs.writeTextAtomic(root, "/usr/local/bin/celular", SCRIPT)
            ConfinedFs.chmod(root, "/usr/local/bin/celular", readable = true, writable = true, executable = true)
        }
        ConfinedFs.ensureDir(root, "/root/.claude")
        val notes = File(root, "root/.claude/CLAUDE.md")
        val old = if (notes.isFile && !Files.isSymbolicLink(notes.toPath())) notes.readText() else null
        if (old == null || (old.startsWith("# ALFORGE") && !old.contains("`celular"))) {
            ConfinedFs.writeTextAtomic(root, "/root/.claude/CLAUDE.md", UserFolder.AI_NOTES)
        }
    }

    private fun serve(app: Context, root: File) {
        val inbox = ConfinedFs.ensureDir(root, "/root/.celular/in") ?: return
        ConfinedFs.ensureDir(root, "/root/.celular/out") ?: return
        for (f in inbox.listFiles().orEmpty()) {
            val id = f.name
            val valid = Regex("[0-9]+-[0-9]+").matches(id) && !Files.isSymbolicLink(f.toPath()) && f.isFile && f.length() < 8000
            val text = if (valid) f.readText() else ""
            f.delete()
            if (!valid) continue
            val cmd = text.substringBefore('\n').trim()
            val arg = text.substringAfter('\n', "").trim()
            val reply = runCatching { "ok\n" + run(app, cmd, arg) }.getOrElse { "erro\n" + (it.message ?: "falhou") }
            ConfinedFs.writeTextAtomic(root, "/root/.celular/out/$id", reply + "\n")
        }
    }

    private fun confirm(question: String) {
        val a = activity ?: error("abra o ALFORGE na tela para confirmar")
        val done = CountDownLatch(1)
        var yes = false
        var dialog: AlertDialog? = null
        a.runOnUiThread {
            runCatching {
                dialog = AlertDialog.Builder(a).setTitle("A IA quer:").setMessage(question)
                    .setPositiveButton("Permitir") { _, _ -> yes = true }
                    .setNegativeButton("Negar", null)
                    .setOnDismissListener { done.countDown() }
                    .show()
            }.onFailure { done.countDown() }
        }
        done.await(50, TimeUnit.SECONDS)
        a.runOnUiThread { runCatching { dialog?.dismiss() } }
        check(yes) { "o usuario nao permitiu" }
    }

    private fun open(intent: Intent) {
        val a = activity ?: error("abra o ALFORGE na tela")
        a.runOnUiThread { runCatching { a.startActivity(intent) } }
    }

    private fun run(app: Context, cmd: String, arg: String): String = when (cmd) {
        "ajuda" -> HELP
        "notificar" -> {
            val nm = app.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("ia", "Avisos da IA", NotificationManager.IMPORTANCE_DEFAULT))
            nm.notify(2, Notification.Builder(app, "ia").setContentTitle("ALFORGE").setContentText(arg)
                .setStyle(Notification.BigTextStyle().bigText(arg))
                .setSmallIcon(android.R.drawable.ic_dialog_info).setAutoCancel(true).build())
            "enviado"
        }
        "falar" -> {
            var engine = tts
            if (engine == null) {
                val ready = CountDownLatch(1)
                var status = TextToSpeech.ERROR
                engine = TextToSpeech(app) { status = it; ready.countDown() }
                ready.await(10, TimeUnit.SECONDS)
                if (status != TextToSpeech.SUCCESS) { engine.shutdown(); error("voz indisponivel") }
                tts = engine
            }
            engine.language = java.util.Locale("pt", "BR")
            check(engine.speak(arg, TextToSpeech.QUEUE_ADD, null, "ia") == TextToSpeech.SUCCESS) { "nao foi possivel falar" }
            "falando"
        }
        "vibrar" -> {
            @Suppress("DEPRECATION")
            val v = app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            v.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE))
            "vibrou"
        }
        "lanterna" -> {
            check(arg == "ligar" || arg == "desligar") { "use ligar ou desligar" }
            val cm = app.getSystemService(CameraManager::class.java)
            val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                ?: error("sem lanterna")
            cm.setTorchMode(id, arg == "ligar")
            arg
        }
        "bateria" -> {
            val i = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: error("sem dados")
            val pct = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            "$pct%" + if (charging) " carregando" else ""
        }
        "copiar" -> {
            Handler(Looper.getMainLooper()).post { app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("ALFORGE", arg)) }
            "copiado"
        }
        "colar" -> {
            confirm("Ler o texto copiado no celular")
            app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(app)?.toString().orEmpty()
        }
        "apps" -> {
            val pm = app.packageManager
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.loadLabel(pm).toString() + "  " + it.activityInfo.packageName }.sorted().distinct().joinToString("\n")
        }
        "abrir" -> {
            val intent = app.packageManager.getLaunchIntentForPackage(arg) ?: error("app nao encontrado (veja: celular apps)")
            confirm("Abrir o app $arg")
            open(intent)
            "aberto"
        }
        "link" -> {
            val uri = Uri.parse(arg)
            check(uri.scheme == "http" || uri.scheme == "https") { "somente links http ou https" }
            confirm("Abrir o link:\n$arg")
            open(Intent(Intent.ACTION_VIEW, uri))
            "aberto"
        }
        "compartilhar" -> {
            confirm("Compartilhar o texto:\n$arg")
            open(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, arg), "Compartilhar"))
            "aberto"
        }
        else -> error("comando desconhecido; use: celular ajuda")
    }
}
