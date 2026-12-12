package com.junior.vscodeweb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fase 2: baixa/extrai o payload (Ubuntu + code-server + Codex) na primeira
 * execucao, aplica os patches e mantem o servidor via proot (watchdog interno).
 */
class ServerService : Service() {
    private lateinit var binDir: File
    private lateinit var libDir: File
    private lateinit var rootfs: File
    private lateinit var resolv: File
    private lateinit var logFile: File

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundWith("Iniciando...")
        Thread { runAll() }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    // ---------------- setup ----------------
    private fun runAll() {
        try {
            binDir = File(filesDir, "bin").apply { mkdirs() }
            libDir = File(filesDir, "lib").apply { mkdirs() }
            rootfs = File(filesDir, "rootfs").apply { mkdirs() }
            resolv = File(filesDir, "resolv.conf")
            logFile = File(filesDir, "server.log")
            copyProotAssets()
            log("nativeLibDir=${applicationInfo.nativeLibraryDir} prootLib=${File(applicationInfo.nativeLibraryDir, "libproot.so").exists()} loader=${File(applicationInfo.nativeLibraryDir, "libprootloader.so").exists()}")
            if (!resolv.exists()) resolv.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
            ensureUbuntu()
            ensureCodeServer()
            ensureCodex()
            ensureDirsAndConfig()
            ensureExtension()
            applyPatches()
            watchdogLoop()
        } catch (e: Exception) {
            setStatus("Erro: ${e.message}")
            log("setup falhou: ${e.stackTraceToString()}")
            Thread.sleep(15000)
            Thread { runAll() }.start() // tenta de novo
        }
    }

    private fun copyProotAssets() {
        val jobs = listOf(
            "lib/libtalloc.so.2" to File(libDir, "libtalloc.so.2"),
            "lib/libandroid-shmem.so" to File(libDir, "libandroid-shmem.so")
        )
        for ((asset, dest) in jobs) {
            if (!dest.exists() || dest.length() == 0L) {
                dest.parentFile?.mkdirs()
                assets.open(asset).use { input -> dest.outputStream().use { input.copyTo(it) } }
            }
        }
        try { Os.chmod(File(binDir, "proot").absolutePath, 0x1ED) } catch (e: Exception) { }
        try { Os.chmod(File(binDir, "proot-loader").absolutePath, 0x1ED) } catch (e: Exception) { }
    }

    private fun downloadTo(url: String, name: String, pctRange: Pair<Int, Int>) {
        val dest = File(filesDir, "tmp-$name")
        Payloads.download(url, dest) { p ->
            progressPct = if (p < 0) -1 else pctRange.first + (pctRange.second - pctRange.first) * p / 100
        }
        tmpDownload = dest
    }

    @Volatile private var tmpDownload: File? = null

    private fun ensureUbuntu() {
        if (File(rootfs, "etc/os-release").exists()) return
        setStatus("Baixando Ubuntu (primeira vez)...")
        downloadTo(UBUNTU_URL, "ubuntu.tar.gz", 0 to 30)
        setStatus("Extraindo Ubuntu...")
        Payloads.extractTarGz(tmpDownload!!, rootfs, false)
        tmpDownload?.delete(); tmpDownload = null
    }

    private fun ensureCodeServer() {
        val marker = File(rootfs, "opt/code-server/lib/node")
        if (marker.exists()) return
        setStatus("Baixando code-server...")
        val ver = Payloads.latestTag("coder/code-server", "v")
        val url = "https://github.com/coder/code-server/releases/download/v$ver/code-server-$ver-linux-arm64.tar.gz"
        downloadTo(url, "code-server.tar.gz", 30 to 70)
        setStatus("Extraindo code-server...")
        val dest = File(rootfs, "opt/code-server").apply { mkdirs() }
        Payloads.extractTarGz(tmpDownload!!, dest, true)
        tmpDownload?.delete(); tmpDownload = null
    }

    private fun ensureCodex() {
        val marker = File(rootfs, "usr/local/bin/codex")
        if (marker.exists()) return
        setStatus("Baixando Codex...")
        val ver = Payloads.latestTag("openai/codex", "rust-v")
        for (a in listOf("codex", "codex-app-server", "bwrap")) {
            val url = "https://github.com/openai/codex/releases/download/rust-v$ver/$a-aarch64-unknown-linux-musl.tar.gz"
            downloadTo(url, "$a.tar.gz", 70 to 90)
            val tmpDir = File(filesDir, "cx-$a").apply { mkdirs() }
            Payloads.extractTarGz(tmpDownload!!, tmpDir, false)
            val bin = tmpDir.listFiles()?.firstOrNull { it.name.endsWith("-aarch64-unknown-linux-musl") }
            if (bin != null) {
                val dest = File(rootfs, "usr/local/bin/$a")
                dest.parentFile?.mkdirs()
                bin.inputStream().use { i -> dest.outputStream().use { i.copyTo(it) } }
                try { Os.chmod(dest.absolutePath, 0x1ED) } catch (e: Exception) { }
            }
            tmpDownload?.delete(); tmpDownload = null
            tmpDir.deleteRecursively()
        }
    }

    private fun ensureDirsAndConfig() {
        File(rootfs, "root/.codex").mkdirs()
        File(rootfs, "root/uploads").mkdirs()
        File(rootfs, "root/.local/share/code-server/User").mkdirs()
        File(rootfs, "root/.local/share/code-server/extensions").mkdirs()
        val cfg = File(rootfs, "root/.codex/config.toml")
        if (!cfg.exists()) cfg.writeText("sandbox_mode = \"danger-full-access\"\n")
        // CA bundle pro TLS (token exchange do login do Codex -> auth.openai.com)
        try {
            val certDir = File(rootfs, "etc/ssl/certs").apply { mkdirs() }
            assets.open("ca-certificates.crt").use { i -> File(certDir, "ca-certificates.crt").outputStream().use { i.copyTo(it) } }
        } catch (e: Exception) { log("ca bundle: ${e.message}") }
    }

    private fun ensureExtension() {
        val extBase = File(rootfs, "root/.local/share/code-server/extensions")
        val has = extBase.listFiles()?.any { it.name.startsWith("openai.chatgpt-") } == true
        val hasCodex = extBase.listFiles()?.any { it.name.startsWith("openai.codex") } == true
        if (has || hasCodex) return
        setStatus("Instalando extensão do Codex...")
        runProotBash("export PATH=/opt/code-server/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; code-server --install-extension openai.chatgpt")
    }

    private fun applyPatches() {
        setStatus("Ajustando detalhes (tela cheia, fonte 20)...")
        // fullscreen no primeiro gesto
        try {
            val wb = File(rootfs, "opt/code-server/lib/vscode/out/vs/code/browser/workbench/workbench.html")
            if (wb.exists()) {
                var h = wb.readText()
                if (!h.contains("__MOBILE_CONTROLS__")) {
                    val snippet = "<script>/*__MOBILE_CONTROLS__*/(function(){try{var h=function(){var el=document.documentElement;if(el.requestFullscreen){try{var p=el.requestFullscreen();if(p&&p.catch)p.catch(function(){});}catch(e){}}document.removeEventListener('pointerdown',h,true);document.removeEventListener('keydown',h,true);};document.addEventListener('pointerdown',h,true);document.addEventListener('keydown',h,true);function key(k,c,ctrl){var o={key:k,code:c,bubbles:true,cancelable:true,ctrlKey:!!ctrl};var t=document.activeElement||document.body;t.dispatchEvent(new KeyboardEvent('keydown',o));t.dispatchEvent(new KeyboardEvent('keyup',o));}var bar=document.createElement('div');bar.style.cssText='position:fixed;right:10px;bottom:12px;z-index:99999;display:flex;gap:8px';function mk(txt,fn){var b=document.createElement('button');b.textContent=txt;b.style.cssText='width:52px;height:52px;border-radius:50%;border:1px solid #666;background:rgba(30,30,30,.85);color:#fff;font-size:18px';b.addEventListener('touchstart',function(e){e.preventDefault();fn();},{passive:false});b.addEventListener('mousedown',function(e){e.preventDefault();fn();});bar.appendChild(b);}mk('⎋',function(){key('Escape','Escape',false);});mk('✕',function(){key('w','KeyW',true);});(document.body||document.documentElement).appendChild(bar);}catch(e){}})();</" + "script>"
                    val startTag = "<script>/*__FULLSCREEN_ON_GESTURE__*/"
                    val si = h.indexOf(startTag)
                    h = if (si >= 0) {
                        val end = h.indexOf("</" + "script>", si)
                        if (end >= 0) h.substring(0, si) + snippet + h.substring(end + 9) else h
                    } else if (h.contains("</body>")) {
                        h.replace("</body>", snippet + "</body>")
                    } else h
                    wb.writeText(h)
                }
            }
        } catch (e: Exception) { log("patch fullscreen: ${e.message}") }
        // anexo abre na pasta de uploads
        try {
            val extDir = File(rootfs, "root/.local/share/code-server/extensions")
            val extJs = extDir.listFiles()?.firstOrNull { it.name.startsWith("openai.chatgpt-") }
                ?.let { File(it, "out/extension.js") }
            if (extJs != null && extJs.exists()) {
                var s = extJs.readText()
                val anchor = "XKe.window.showOpenDialog({canSelectFiles:"
                if (s.split(anchor).size - 1 == 1 && !s.contains("defaultUri:XKe.Uri.file")) {
                    s = s.replace(anchor, "XKe.window.showOpenDialog({defaultUri:XKe.Uri.file(\"/root/uploads\"),canSelectFiles:")
                    extJs.writeText(s)
                }
            }
        } catch (e: Exception) { log("patch attach: ${e.message}") }
        // fonte 20
        try {
            val sp = File(rootfs, "root/.local/share/code-server/User/settings.json")
            val obj = if (sp.exists()) try { JSONObject(sp.readText()) } catch (e: Exception) { JSONObject() } else JSONObject()
            obj.put("editor.fontSize", 20)
            sp.parentFile?.mkdirs()
            sp.writeText(obj.toString(2))
        } catch (e: Exception) { log("patch fonte: ${e.message}") }
        // extensao local (botao Site local)
        try {
            val dest = File(rootfs, "root/.local/share/code-server/extensions/local.abrir-site-local")
            dest.mkdirs()
            for (f in listOf("package.json", "extension.js")) {
                val df = File(dest, f)
                if (!df.exists()) assets.open("ext/local.abrir-site-local/$f").use { i -> df.outputStream().use { i.copyTo(it) } }
            }
        } catch (e: Exception) { log("ext local: ${e.message}") }
        progressPct = 100
    }

    // ---------------- execucao (proot) ----------------
    private fun prootProcess(innerCmd: String): Process {
        val args = mutableListOf(
            "/system/bin/linker64",
            File(applicationInfo.nativeLibraryDir, "libproot.so").absolutePath,
            "-r", rootfs.absolutePath,
            "-b", "/proc", "-b", "/dev", "-b", "/sys",
            "-b", "${resolv.absolutePath}:/etc/resolv.conf"
        )
        if (Environment.isExternalStorageManager()) {
            args.addAll(listOf("-b", "/storage/emulated/0:/sdcard"))
        }
        args.addAll(listOf("-w", "/root", "/bin/bash", "-c", innerCmd))
        val pb = ProcessBuilder(args)
        pb.environment()["PROOT_LOADER"] = File(applicationInfo.nativeLibraryDir, "libprootloader.so").absolutePath
        pb.environment()["LD_LIBRARY_PATH"] = libDir.absolutePath
        pb.environment()["SSL_CERT_FILE"] = "/etc/ssl/certs/ca-certificates.crt"
        pb.environment()["HOME"] = "/root"
        pb.environment()["TERM"] = "xterm-256color"
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
        return pb.start()
    }

    private fun runProotBash(cmd: String): Int {
        return try {
            val p = prootProcess(cmd)
            p.waitFor()
        } catch (e: Exception) {
            log("runProotBash falhou: ${e.message}")
            -1
        }
    }

    private fun watchdogLoop() {
        while (true) {
            try {
                setStatus("Iniciando servidor...")
                ready = false
                val inner = "export PATH=/opt/code-server/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; exec code-server --bind-addr 0.0.0.0:8080 --auth none --reconnection-grace-time 86400"
                val p = prootProcess(inner)
                pollReady(p)
                val code = p.waitFor()
                if (!ready) setStatus("Caiu (exit $code): ${lastLogLine()}")
            } catch (e: Exception) {
                setStatus("Erro: ${e.message}")
                log("watchdog: ${e.message}")
            }
            ready = false
            Thread.sleep(5000)
        }
    }

    private fun lastLogLine(): String {
        return try {
            if (!logFile.exists()) return "sem log"
            val start = maxOf(0L, logFile.length() - 4096)
            logFile.inputStream().use { ins ->
                var skipped = 0L
                while (skipped < start) {
                    val nn = ins.skip(start - skipped)
                    if (nn <= 0) break
                    skipped += nn
                }
                val text = ins.readBytes().toString(Charsets.UTF_8)
                text.lineSequence().lastOrNull { it.isNotBlank() }?.take(140) ?: "sem log"
            }
        } catch (e: Exception) { "sem log" }
    }

    private fun pollReady(p: Process) {
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline && p.isAlive) {
            try {
                val c = (URL("http://127.0.0.1:8080/").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 2000; readTimeout = 2000
                }
                val code = c.responseCode
                c.disconnect()
                if (code in 200..399) {
                    ready = true
                    setStatus("VS Code pronto")
                    return
                }
            } catch (e: Exception) { /* servidor ainda subindo */ }
            Thread.sleep(2000)
        }
    }

    // ---------------- notificacao/status ----------------
    private fun setStatus(text: String) {
        statusText = text
        try {
            val n = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("VS Code Web")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build()
            getSystemService(NotificationManager::class.java).notify(1, n)
        } catch (e: Exception) { }
    }

    private fun startForegroundWith(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "VS Code Web", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("VS Code Web")
            .setContentText(text)
            .setOngoing(true)
            .build()
        statusText = text
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, n)
        }
    }

    private fun log(msg: String) {
        try { logFile.appendText("[${System.currentTimeMillis()}] $msg\n") } catch (e: Exception) { }
    }

    companion object {
        private const val CHANNEL_ID = "server"
        private const val UBUNTU_URL = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz"
        @Volatile var statusText: String = "Iniciando..."
        @Volatile var progressPct: Int = -1
        @Volatile var ready: Boolean = false
    }
}
