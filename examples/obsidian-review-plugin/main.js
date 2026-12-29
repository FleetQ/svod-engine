"use strict";
// Svod memory review: an example Obsidian plugin (no build step, no dependencies).
// It lists the Svod review queue in a side view and approves, declines or reopens memories
// through the engine's App API. Every request goes through requestUrl, so browser CORS does not apply.
const { Plugin, ItemView, PluginSettingTab, Setting, Notice, requestUrl } = require("obsidian");

const VIEW_TYPE = "svod-review";
const DEFAULTS = { engineUrl: "http://127.0.0.1:7517", apiKey: "", vaultId: "" };

function unreachable(e) {
  return "Cannot reach the Svod engine: " + (e && e.message ? e.message : e);
}

class SvodClient {
  constructor(plugin) { this.plugin = plugin; }

  url(path, params) {
    const s = this.plugin.settings;
    const q = Object.assign({}, params || {});
    if (s.vaultId) q.vault = s.vaultId;
    const qs = Object.keys(q).map((k) => encodeURIComponent(k) + "=" + encodeURIComponent(q[k])).join("&");
    return s.engineUrl.replace(/\/+$/, "") + path + (qs ? "?" + qs : "");
  }

  async request(method, path, params, body) {
    const headers = {};
    if (this.plugin.settings.apiKey) headers["Authorization"] = "Bearer " + this.plugin.settings.apiKey;
    const req = { url: this.url(path, params), method, headers, throw: false };
    if (body !== undefined) {
      headers["Content-Type"] = "application/json";
      req.body = JSON.stringify(body);
    }
    const res = await requestUrl(req);
    let json = null;
    try { json = res.json; } catch (_) { json = null; }
    return { status: res.status, json };
  }

  list() { return this.request("GET", "/api/v1/memory/review", { limit: 100 }); }
  history(path) { return this.request("GET", "/api/v1/file/history", { path, max: 2 }); }
  diff(path, from, to) { return this.request("GET", "/api/v1/file/diff", { path, from, to }); }
  review(path, action, expectedRevision, reason) {
    const body = { path, action, expectedRevision };
    // Only when typed: an engine before contract 0.44.0 rejects the unknown key.
    if (reason && reason.trim()) body.reason = reason.trim();
    return this.request("POST", "/api/v1/memory/review", null, body);
  }
}

class ReviewView extends ItemView {
  constructor(leaf, plugin) {
    super(leaf);
    this.plugin = plugin;
    this.reviewed = new Map(); // path -> { item, status, revision }, this session only
    this.reasons = new Map(); // path -> the reason typed in its row, not yet sent
    this.refreshSeq = 0; // only the latest refresh may draw
    this.busy = new Set(); // paths with a decision being sent
    this.rowControls = new Map(); // path -> decision buttons and reason input of the row on screen
  }
  getViewType() { return VIEW_TYPE; }
  getDisplayText() { return "Svod memory review"; }
  getIcon() { return "check-circle"; }

  async onOpen() {
    this.contentEl.empty();
    this.headerEl = this.contentEl.createDiv();
    this.listEl = this.contentEl.createDiv();
    await this.refresh();
  }

  async refresh() {
    // A reason typed for one engine or vault must not be sent with a note at the same path in another.
    const source = this.plugin.settings.engineUrl + "\n" + this.plugin.settings.vaultId;
    if (this.reasonsSource !== source) this.reasons.clear();
    this.reasonsSource = source;
    const seq = ++this.refreshSeq;
    this.headerEl.empty();
    this.listEl.empty();
    this.rowControls.clear();
    const bar = this.headerEl.createDiv({ cls: "svod-review-buttons" });
    const btn = bar.createEl("button", { text: "Refresh" });
    btn.disabled = true;
    btn.addEventListener("click", () => this.refresh());
    const loading = this.listEl.createDiv({ cls: "svod-review-meta", attr: { role: "status" }, text: "Loading the review queue..." });
    let res;
    try {
      res = await this.plugin.client.list();
    } catch (e) {
      if (seq !== this.refreshSeq) return;
      loading.remove();
      btn.disabled = false;
      this.listEl.createDiv({ text: unreachable(e) });
      return;
    }
    if (seq !== this.refreshSeq) return;
    loading.remove();
    btn.disabled = false;
    if (res.status === 401 || res.status === 403) {
      this.listEl.createDiv({ text: "The engine refused the request. Set an API key in the plugin settings." });
      return;
    }
    if (res.status !== 200 || !res.json) {
      this.listEl.createDiv({ text: "Could not load the review queue (HTTP " + res.status + ")." });
      return;
    }
    bar.createSpan({ cls: "svod-review-meta", text: " " + res.json.total + " awaiting review" });
    const items = res.json.items || [];
    const paths = new Set(items.map((i) => i.path));
    this.reviewed.forEach((r, path) => { if (paths.has(path)) this.reviewed.delete(path); });
    items.forEach((item) => this.renderRow(item, null));
    this.reviewed.forEach((r) => this.renderRow(r.item, r));
    if (items.length === 0 && this.reviewed.size === 0) this.listEl.createDiv({ text: "Nothing to review." });
  }

  renderRow(item, done) {
    const row = this.listEl.createDiv({ cls: "svod-review-row" });
    row.createDiv({ cls: "svod-review-title", text: item.title || item.path });
    const status = done ? done.status : item.status;
    let changedBy = null;
    let waiting = null;
    if (!done) {
      const person = item.author && item.author !== item.agent ? " (" + item.author + ")" : "";
      if (item.agent) changedBy = "last change by " + item.agent + person;
      else if (item.author) changedBy = "last change by " + item.author;
      if (typeof item.waitDays === "number") {
        waiting = item.waitDays === 0 ? "waiting less than a day"
          : item.waitDays === 1 ? "waiting 1 day" : "waiting " + item.waitDays + " days";
      }
    }
    const meta = [item.path, item.type, status, item.confidence != null ? "confidence " + item.confidence : null, item.source ? "source " + item.source : null, changedBy, waiting]
      .filter(Boolean).join(" · ");
    row.createDiv({ cls: "svod-review-meta", text: meta });
    const badges = row.createDiv();
    if (item.needsReview) badges.createSpan({ cls: "svod-review-badge", text: "needs review" });
    if (item.contradicts) badges.createSpan({ cls: "svod-review-badge", text: "contradicts " + item.contradicts });
    if (item.supersedes) badges.createSpan({ cls: "svod-review-badge", text: "supersedes " + item.supersedes });
    const controls = []; // locked while a decision for this path is being sent
    if (!done) {
      const reason = row.createEl("input", {
        cls: "svod-review-reason",
        type: "text",
        attr: { maxlength: "500", placeholder: "Reason (optional)", "aria-label": "Reason for " + item.path + ", optional" },
      });
      reason.value = this.reasons.get(item.path) || "";
      reason.addEventListener("input", () => this.reasons.set(item.path, reason.value));
      controls.push(reason);
    }
    const buttons = row.createDiv({ cls: "svod-review-buttons" });
    const diffEl = row.createEl("pre", { cls: "svod-review-diff" });
    diffEl.hide();

    const add = (text, fn) => {
      const button = buttons.createEl("button", { text });
      button.addEventListener("click", fn);
      return button;
    };
    add("Open", () => this.openNote(item.path));
    const change = add("Show change", () => this.showChange(item.path, diffEl, change));
    const revision = done ? done.revision : item.revision;
    if (done) {
      controls.push(add("Reopen", () => this.act(item, "reopen", revision)));
    } else {
      controls.push(add("Approve", () => this.act(item, "approve", revision)));
      controls.push(add("Decline", () => this.act(item, "decline", revision)));
    }
    this.rowControls.set(item.path, controls);
    if (this.busy.has(item.path)) controls.forEach((c) => { c.disabled = true; });
  }

  openNote(path) {
    const file = this.app.vault.getAbstractFileByPath(path);
    if (!file) { new Notice("Note not found in this vault: " + path); return; }
    this.app.workspace.getLeaf(false).openFile(file);
  }

  async showChange(path, el, btn) {
    btn.disabled = true;
    el.empty();
    el.show();
    el.setText("Loading...");
    try {
      const h = await this.plugin.client.history(path);
      const commits = h.json && h.json.commits;
      if (h.status !== 200 || !commits) { el.setText("Could not load history (HTTP " + h.status + ")."); return; }
      if (commits.length < 2) { el.setText("new memory"); return; }
      const d = await this.plugin.client.diff(path, commits[1].commit, commits[0].commit);
      if (d.status !== 200 || !d.json) { el.setText("Could not load the change (HTTP " + d.status + ")."); return; }
      el.empty();
      d.json.diff.split("\n").forEach((line) => {
        const cls = line.startsWith("+") && !line.startsWith("+++") ? "svod-diff-add"
          : line.startsWith("-") && !line.startsWith("---") ? "svod-diff-del" : null;
        el.createDiv({ cls: cls || undefined, text: line });
      });
    } catch (e) {
      el.setText(unreachable(e));
    } finally {
      btn.disabled = false;
    }
  }

  // Looks the controls up at call time, so a row redrawn during the request is unlocked too.
  setBusy(path, on) {
    if (on) this.busy.add(path);
    else this.busy.delete(path);
    (this.rowControls.get(path) || []).forEach((c) => { c.disabled = on; });
  }

  async act(item, action, revision) {
    if (this.busy.has(item.path)) return;
    this.setBusy(item.path, true);
    let res;
    try {
      res = await this.plugin.client.review(item.path, action, revision, this.reasons.get(item.path));
    } catch (e) {
      new Notice(unreachable(e) + ". The decision may not have been saved; refresh to check.");
      return;
    } finally {
      this.setBusy(item.path, false);
    }
    if (res.status === 200 && res.json) {
      this.reasons.delete(item.path);
      if (action === "reopen") this.reviewed.delete(item.path);
      else this.reviewed.set(item.path, { item, status: res.json.status, revision: res.json.revision });
      new Notice(item.path + " → " + res.json.status);
    } else if (res.status === 409) {
      const superseded = res.json && res.json.error === "superseded";
      new Notice(superseded && res.json.message ? res.json.message : item.path + " changed since loaded; reloading.");
    } else if (res.status === 403 && res.json && res.json.error === "own_agent_proposal") {
      new Notice(res.json.message);
      return;
    } else if (res.status === 403 && res.json && res.json.error === "not_approver") {
      new Notice(res.json.message);
      return;
    } else if (res.status === 401 || res.status === 403) {
      new Notice("Approving needs an API key with write access to this vault. Set one in the plugin settings.");
      return;
    } else {
      new Notice("Review failed (HTTP " + res.status + ")" + (res.json && res.json.message ? ": " + res.json.message : ""));
    }
    await this.refresh();
  }
}

class SvodSettingTab extends PluginSettingTab {
  constructor(app, plugin) { super(app, plugin); this.plugin = plugin; }
  display() {
    const el = this.containerEl;
    el.empty();
    const field = (name, desc, key, placeholder) => new Setting(el).setName(name).setDesc(desc).addText((t) =>
      t.setPlaceholder(placeholder).setValue(this.plugin.settings[key]).onChange(async (v) => {
        this.plugin.settings[key] = v.trim();
        await this.plugin.saveSettings();
      }));
    field("Engine URL", "Where the Svod App API listens.", "engineUrl", DEFAULTS.engineUrl);
    field("API key", "Needs write access to approve or decline. Not needed from 127.0.0.1 with localAdmin.", "apiKey", "");
    field("Vault id", "Optional. Leave empty for the default vault.", "vaultId", "");
  }
}

module.exports = class SvodReviewPlugin extends Plugin {
  async onload() {
    this.settings = Object.assign({}, DEFAULTS, await this.loadData());
    this.client = new SvodClient(this);
    this.registerView(VIEW_TYPE, (leaf) => new ReviewView(leaf, this));
    this.addRibbonIcon("check-circle", "Svod memory review", () => this.activateView());
    this.addCommand({ id: "open-review", name: "Open memory review", callback: () => this.activateView() });
    this.addSettingTab(new SvodSettingTab(this.app, this));
  }

  async saveSettings() { await this.saveData(this.settings); }

  async activateView() {
    const { workspace } = this.app;
    let leaf = workspace.getLeavesOfType(VIEW_TYPE)[0];
    if (!leaf) {
      leaf = workspace.getRightLeaf(false);
      await leaf.setViewState({ type: VIEW_TYPE, active: true });
    }
    workspace.revealLeaf(leaf);
  }

  onunload() { this.app.workspace.detachLeavesOfType(VIEW_TYPE); }
};
