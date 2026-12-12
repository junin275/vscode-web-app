const vscode = require('vscode');
const http = require('http');

async function detectUrl() {
  const ports = [5173, 5174, 3000, 3001, 5500, 4173, 8000, 5000, 8888];
  for (const p of ports) {
    const ok = await new Promise((resolve) => {
      const req = http.get({ host: '127.0.0.1', port: p, path: '/', timeout: 350 }, (res) => { res.resume(); resolve(true); });
      req.on('error', () => resolve(false));
      req.on('timeout', () => { req.destroy(); resolve(false); });
    });
    if (ok) return 'http://localhost:' + p;
  }
  return null;
}

async function openEmbedded(url) {
  let opened = false;
  try { await vscode.commands.executeCommand('simpleBrowser.show', url); opened = true; } catch (e) { /* fallback */ }
  if (!opened) { await vscode.env.openExternal(vscode.Uri.parse(url)); return; }
  if (/^http:\/\//i.test(url)) {
    const sel = await vscode.window.showInformationMessage(
      'Abriu no navegador do VS Code. Se ficar em branco, toque para abrir no navegador:',
      'Abrir no navegador'
    );
    if (sel === 'Abrir no navegador') await vscode.env.openExternal(vscode.Uri.parse(url));
  }
}

async function pickAndOpen(rawUrl) {
  let url = String(rawUrl || '').trim();
  if (!url) return;
  if (!/^https?:\/\//i.test(url)) url = 'http://' + url;
  const choice = await vscode.window.showQuickPick([
    { label: '$(globe) Abrir no navegador do VS Code', description: url, target: 'emb' },
    { label: '$(link-external) Abrir no navegador (externo)', description: url, target: 'ext' }
  ], { placeHolder: 'Como abrir o link?' });
  if (!choice) return;
  if (choice.target === 'emb') await openEmbedded(url);
  else await vscode.env.openExternal(vscode.Uri.parse(url));
}

async function show(argUrl) {
  if (typeof argUrl === 'string' && argUrl) { await pickAndOpen(argUrl); return; }
  const detected = await detectUrl();
  if (detected) { await openEmbedded(detected); return; }
  const url = await vscode.window.showInputBox({
    prompt: 'URL do site local (nada detectado nas portas comuns)',
    value: 'http://localhost:5173',
    placeHolder: 'http://localhost:5173',
    validateInput: (v) => (v && v.trim() ? null : 'Digite a URL')
  });
  if (url) await pickAndOpen(url);
}

const URL_RE = /https?:\/\/[^\s"'<>()\[\]]+/g;
function cleanUrl(u) { return u.replace(/[.,;:!?]+$/, ''); }

function activate(ctx) {
  ctx.subscriptions.push(vscode.commands.registerCommand('abrirSiteLocal.show', show));

  const item = vscode.window.createStatusBarItem(vscode.StatusBarAlignment.Right, 100);
  item.text = '$(globe) Site local';
  item.tooltip = 'Abrir site local (detecta a porta automaticamente)';
  item.command = 'abrirSiteLocal.show';
  ctx.subscriptions.push(item);
  item.show();

  // Links em qualquer arquivo aberto: clicar -> pergunta onde abrir
  const linkProvider = {
    provideDocumentLinks(doc) {
      const links = [];
      const text = doc.getText();
      let m;
      URL_RE.lastIndex = 0;
      while ((m = URL_RE.exec(text)) !== null) {
        const url = cleanUrl(m[0]);
        if (!url || url.length <= 8) continue;
        const start = doc.positionAt(m.index);
        const end = doc.positionAt(m.index + url.length);
        const target = vscode.Uri.parse('command:abrirSiteLocal.show?' + encodeURIComponent(JSON.stringify([url])));
        links.push(new vscode.DocumentLink(new vscode.Range(start, end), target));
      }
      return links;
    }
  };
  ctx.subscriptions.push(vscode.languages.registerDocumentLinkProvider({ scheme: 'file' }, linkProvider));
  ctx.subscriptions.push(vscode.languages.registerDocumentLinkProvider({ scheme: 'untitled' }, linkProvider));

  // Links no terminal (qualquer site)
  if (typeof vscode.window.registerTerminalLinkProvider === 'function') {
    ctx.subscriptions.push(vscode.window.registerTerminalLinkProvider({
      provideTerminalLinks(context) {
        const line = (context && context.line) || '';
        const re = /https?:\/\/[^\s'"\)\]]+/g;
        const links = [];
        let mm;
        while ((mm = re.exec(line)) !== null) links.push({ startIndex: mm.index, length: mm[0].length, data: mm[0] });
        return links;
      },
      handleTerminalLink(link) { pickAndOpen(link.data); }
    }));
  }
}

function deactivate() {}
module.exports = { activate, deactivate };
