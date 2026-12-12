# VS Code Web — app Android (Kotlin)

App Android que embute o **VS Code web modificado** (code-server + extensão Codex)
e abre direto em tela cheia, como um app normal.

## Estado
- **Fase 1 (este commit):** shell do app — `WebView` fullscreen imersivo apontando
  pra `http://127.0.0.1:8080/` + `ServerService` em foreground (só a notificação).
- **Fase 2 (próxima):** embutir `proot` (arm64) + rootfs Ubuntu + code-server +
  Codex como assets, extrair na primeira abertura e subir o servidor pelo serviço.
  Build do APK via GitHub Actions (aba *Actions* → run → artifact `vscode-web-app-debug`).

## Build local
Requer Android SDK + Gradle 8.7 + JDK 17:
```bash
gradle assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Roadmap fase 2
1. `proot` arm64 em `lib/arm64-v8a` (executado via linker do sistema — regra do Android 10+)
2. `assets/rootfs.tar.gz` (Ubuntu base) + `assets/code-server/` extraídos pro `filesDir`
3. `ServerService` gerencia o processo (start/stop/watchdog) e a tela de loading
4. Terminal embutido (pty via proot) — opcional/fase 3
