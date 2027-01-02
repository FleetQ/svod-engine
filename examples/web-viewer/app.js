/* Svod reference viewer — watch agents write, then git-diff their memory.
   Dependency-free. Talks only to the App API (same origin by default). */
(() => {
  "use strict";

  const $ = (id) => document.getElementById(id);
  const feed = $("feed");
  const feedEmpty = $("feedEmpty");
  const statusEl = $("status");
  const endpointEl = $("endpoint");
  const keyEl = $("apiKey");
  const offline = $("offline");

  // Default to the engine that serves this page, including a path prefix (a hosted engine sits
  // behind /t/<team>/); allow override.
  const defaultBase = location.protocol.startsWith("http")
    ? location.origin + location.pathname.replace(/\/[^/]*$/, "")
    : "http://127.0.0.1:7517";
  // Storage is per origin, and one origin can host many viewers (/t/<team>/): key it by the page's path.
  const scope = location.pathname.replace(/[^/]*$/, "");
  const endpointKey = scope === "/" ? "svod.endpoint" : "svod.endpoint:" + scope;
  let base = localStorage.getItem(endpointKey) || defaultBase;
  endpointEl.value = base;
  // A personal API key, needed when the engine is not this machine's own. Kept for this tab only,
  // and per engine URL, so one engine's key is never sent to another.
  const keyStoreKey = () => "svod.key:" + base;
  let apiKey = sessionStorage.getItem(keyStoreKey()) || "";
  keyEl.value = apiKey;

  // The vault every per-vault request goes to; "" leaves the engine to use its default.
  let vaultId = "";
  let vaults = []; // the listed vaults the caller can read; empty when unknown
  const vaultStoreKey = () => "svod.vault:" + base;

  // fetch() with the key, when there is one. A keyless request is the local engine's own UI.
  function send(url, opts = {}) {
    if (!apiKey) return fetch(url, opts);
    return fetch(url, { ...opts, headers: { ...(opts.headers || {}), Authorization: "Bearer " + apiKey } });
  }

  function withVault(url) {
    if (!vaultId) return url;
    return url + (url.includes("?") ? "&" : "?") + "vault=" + encodeURIComponent(vaultId);
  }

  // A request against the chosen vault.
  function api(url, opts = {}) {
    return send(withVault(url), opts);
  }

  let ws = null;
  let reconnectTimer = null;
  let wasOnline = null; // last state passed to setConnected; null until the first call
  const shownCommits = new Set(); // de-dupe agent.activity vs commit.created for the same commit

  // Hash the name, so an agent keeps its colour across reloads and in every pane.
  function colorFor(agent) {
    let h = 0;
    for (const ch of String(agent ?? "")) h = (h * 31 + ch.codePointAt(0)) >>> 0;
    return "c" + (h % 5);
  }

  // Lets a clickable row be reached with Tab and opened with Enter or Space. No role="button":
  // it would replace the row's listitem role, and a search result also holds its own tag buttons.
  function activatable(li, onActivate) {
    li.tabIndex = 0;
    li.addEventListener("click", onActivate);
    li.addEventListener("keydown", (ev) => {
      if (ev.target !== li || (ev.key !== "Enter" && ev.key !== " ")) return;
      ev.preventDefault();
      onActivate(ev);
    });
  }

  // The attributes that tell a row's controls apart.
  const ROW_CONTROLS = ["data-action", "data-review-edit", "data-review-toggle", "data-review-select",
    "data-review-reason", "data-edit-action", "data-conflict-action", "data-trash-action", "data-merge-side"];

  // Where focus is in a list's rows, taken before an action or a redraw removes it. Paths are untrusted
  // text, so they are compared through dataset.path and never put into a selector.
  function rowFocus(list) {
    const focused = document.activeElement;
    const li = focused && focused.closest("li[data-path]");
    if (!li || !list.contains(li)) return null;
    const rows = [...list.querySelectorAll("li[data-path]")];
    const at = rows.indexOf(li);
    const attribute = ROW_CONTROLS.find((a) => focused.hasAttribute(a));
    const value = attribute && focused.getAttribute(attribute);
    return {
      path: li.dataset.path,
      done: li.classList.contains("done"),
      later: li.classList.contains("later"),
      selector: attribute ? (value ? `[${attribute}="${value}"]` : `[${attribute}]`) : null,
      top: focused.scrollTop,
      after: rows.slice(at + 1).map((r) => r.dataset.path),
      before: rows.slice(0, at).reverse().map((r) => r.dataset.path),
    };
  }

  // Puts lost focus back. Another row gets it on the row itself, never on a button, so a repeated
  // Enter cannot decide the next item.
  function settleFocus(list, mark, refresh) {
    if (!mark) return;
    const focused = document.activeElement;
    // Focus that someone has moved elsewhere stays there. Some browsers keep it on a disabled button:
    // one in this list counts as lost, one in another pane is waiting for its own action.
    if (focused && focused !== document.body && !(focused.disabled && list.contains(focused))) return;
    const rows = [...list.querySelectorAll("li[data-path]")];
    const rowFor = (path) => rows.find((li) => li.dataset.path === path);
    let row = rowFor(mark.path);
    // A row just decided or set aside has moved to the end of the list: it counts as gone.
    const same = row && (mark.done || !row.classList.contains("done")) &&
      (mark.later || !row.classList.contains("later")) ? row : null;
    if (same) {
      const control = mark.selector && same.querySelector(mark.selector);
      if (control && !control.disabled) {
        control.focus({ preventScroll: true });
        control.scrollTop = mark.top;
        return;
      }
    } else {
      // Every row of "Recently decided" is done; in the queue a done row is not the next one to decide.
      row = [...mark.after, ...mark.before].map(rowFor)
        .find((r) => r && (list === decidedList || !r.classList.contains("done")));
    }
    if (!row) {
      (list.querySelector(".empty button") || refresh).focus({ preventScroll: true });
      return;
    }
    if (!row.hasAttribute("tabindex")) row.tabIndex = -1;
    row.focus({ preventScroll: true });
    // A tall open row that is gone leaves the list scrolled past the row that takes over.
    if (!same) row.scrollIntoView({ block: "nearest" });
  }

  // Must match style.css's stacking breakpoint (@media (max-width: 1100px)).
  const oneColumn = window.matchMedia("(max-width: 1100px)");

  // In the one-column layout the picked note or diff sits far below the list: bring its heading into
  // view and move focus there. The multi-column layout keeps focus where it is.
  // `from` is the row that opened the pane; its "Back to …" link returns scroll and focus to that row.
  const backFor = { noteHeading: { btn: "noteBack", row: null }, diffHeading: { btn: "diffBack", row: null } };
  // The back link is updated in every layout (style.css hides it in the multi-column ones), so after a
  // resize or rotation into one column it points at the row opened last, not an older one.
  function revealPane(headingId, from) {
    const back = backFor[headingId];
    if (from) {
      back.row = from;
      const btn = $(back.btn);
      btn.textContent = from.closest("#rulesList") ? "Back to rules"
        : from.closest("#browseList") ? "Back to browse"
        : from.closest("#healthList") ? "Back to vault health"
        : from.closest("#searchResults") ? "Back to results"
        : from.closest("#noteHistory") ? "Back to history" : "Back to activity";
      btn.hidden = false;
    }
    if (!oneColumn.matches) return;
    const h = $(headingId);
    h.scrollIntoView({ block: "start" });
    h.focus({ preventScroll: true });
  }

  for (const [headingId, back] of Object.entries(backFor)) {
    $(back.btn).addEventListener("click", () => {
      const row = back.row;
      if (row && row.isConnected) {
        // A row in a closed folder of the tree cannot be scrolled to or focused.
        for (let d = row.closest("details:not([open])"); d; d = row.closest("details:not([open])")) d.open = true;
        row.scrollIntoView({ block: "nearest" });
        row.focus({ preventScroll: true });
        return;
      }
      // The row is gone (a new search, the feed trimmed, another note opened): go somewhere fixed.
      back.row = null;
      $(back.btn).hidden = true;
      const noteOpen = !$("note").classList.contains("hidden");
      (headingId === "diffHeading" && noteOpen ? $("noteHeading") : $("searchQuery")).focus();
    });
  }

  function setConnected(on) {
    statusEl.textContent = on ? "connected" : "disconnected";
    statusEl.className = "status " + (on ? "on" : "off");
    offline.classList.toggle("hidden", on);
    $("offlineUrl").textContent = base;
    // Keep Tab and clicks out of the panes behind the overlay; the header stays usable.
    document.querySelector("main").inert = !on;
    let local = false;
    try { local = ["127.0.0.1", "localhost", "[::1]"].includes(new URL(base).hostname); } catch (_) {}
    $("offlineLocal").hidden = !local;
    $("offlineRemote").hidden = local;
    if (!on && wasOnline !== false) {
      // Rewrite the live region's text so screen readers announce the outage once per change.
      const url = $("offlineUrl");
      $("offlineMsg").replaceChildren("The Svod engine isn't reachable on ", url, ".");
      if (!document.activeElement?.closest(".bar")) $("retry").focus();
    } else if (on && wasOnline === false && document.activeElement === $("retry")) {
      $("searchQuery").focus();
    }
    wasOnline = on;
  }

  // History spans days: older rows show the date instead of the seconds.
  function fmtTime(ts) {
    const d = new Date(ts);
    if (d.toDateString() === new Date().toDateString()) {
      return d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
    }
    return d.toLocaleString([], { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" });
  }

  const VERBS = { write: "wrote", delete: "deleted", move: "moved", promote: "promoted", restore: "restored" };
  // GET /api/v1/changes names how a commit touched a path.
  const KIND_VERBS = { add: "created", modify: "wrote", delete: "deleted", rename: "moved", restore: "restored" };

  function addItem(ev) {
    const d = ev.data || {};
    // We render agent.activity (rich) and api-sourced commit.created; skip noisy duplicates.
    const path = d.path;
    if (!path) return;
    const commit = d.commit || null;
    if (commit && shownCommits.has(commit)) return; // already rendered via agent.activity
    if (commit) shownCommits.add(commit);

    const agent = d.agentId || d.author || (d.source === "watcher" ? "external" : "ui");
    const tool = d.tool || "wrote";

    feedEmpty?.remove();
    const conflict = ev.type === "conflict";
    feed.prepend(feedRow({ agent, verb: VERBS[tool] || tool, path, commit, ts: ev.ts, conflict }));
    trimFeed();
  }

  function feedRow({ agent, verb, path, commit, ts, conflict }) {
    const li = document.createElement("li");
    li.className = "item" + (conflict ? " conflict" : "");
    li.dataset.ts = ts;
    if (commit) { li.classList.add("has-diff"); li.dataset.commit = commit; li.dataset.path = path; }

    li.innerHTML =
      `<span class="agent ${colorFor(agent)}">${esc(agent)}</span>` +
      `<span>${conflict ? `<span class="flag">conflict</span>` : ""}` +
      `<span class="verb">${esc(verb)}</span> <span class="path">${esc(path)}</span></span>` +
      `<span class="when">${fmtTime(ts)}</span>`;

    if (commit) activatable(li, () => selectItem(li, path, commit));
    return li;
  }

  function trimFeed() {
    while (feed.children.length > 200) feed.lastChild.remove();
  }

  // The latest commits, so the feed is not empty on connect and has what was missed while away.
  // Rows already shown (from an earlier load or a live event) are skipped by commit id.
  let changesSeq = 0;
  let feedLiveTimer = null;
  async function loadChanges() {
    const seq = ++changesSeq;
    try {
      const r = await api(`${base}/api/v1/changes?max=50`, { cache: "no-store" });
      if (seq !== changesSeq) return;
      if (r.status === 401) { showLocked(); return; }
      if (r.status === 404) return; // an engine without this route: live events only
      if (!r.ok) throw new Error("HTTP " + r.status);
      const j = await r.json();
      if (seq !== changesSeq) return;
      // A screen reader must not read the whole history out: only what arrives live.
      clearTimeout(feedLiveTimer);
      feed.setAttribute("aria-live", "off");
      for (const c of j.changes || []) {
        if (shownCommits.has(c.commit) || !c.paths?.length) continue;
        // The commit that sets up a new vault holds only engine files: the feed keeps its "Watching for agents" hint.
        if (c.paths.every((p) => p.path === ".trash/.gitkeep" || (p.path === ".gitignore" && p.kind === "add"))) continue;
        shownCommits.add(c.commit);
        feedEmpty?.remove();
        // Live rows name an agent by its id. One not bound to a user has it only in its default author email.
        const agent = c.agent || (c.email || "").match(/^(.+)@agents\.svod\.local$/)?.[1] || c.author;
        const ts = c.epochSeconds * 1000;
        const rows = c.paths.slice(0, 5).map((p) => {
          // A soft delete is listed under its .trash/ path: name the note itself, which the commit's parent holds.
          const path = p.kind === "delete" && p.oldPath ? p.oldPath : p.path;
          // The engine serves no diff inside .trash/ (a purge, for example): such a row is not clickable.
          const commit = path.startsWith(".trash/") ? null : c.commit;
          return feedRow({ agent, verb: KIND_VERBS[p.kind] || p.kind, path, commit, ts });
        });
        const more = c.pathCount - rows.length;
        if (more > 0) {
          const li = document.createElement("li");
          li.className = "item";
          li.dataset.ts = ts;
          li.innerHTML = `<span class="agent ${colorFor(agent)}">${esc(agent)}</span>` +
            `<span class="verb">${more === 1 ? "and 1 more file in this commit" : `and ${esc(more)} more files in this commit`}</span>` +
            `<span class="when">${fmtTime(ts)}</span>`;
          rows.push(li);
        }
        const older = [...feed.children].find((row) => Number(row.dataset.ts) < ts) || null;
        for (const li of rows) feed.insertBefore(li, older);
      }
      trimFeed();
      feedLiveTimer = setTimeout(() => feed.setAttribute("aria-live", "polite"), 1000);
      // An earlier load failed and this one found nothing.
      if (feedEmpty && feedEmpty.isConnected) feedEmpty.textContent = feedWatching;
    } catch (e) {
      if (seq !== changesSeq) return;
      console.error("loading recent changes failed", e);
      if (feedEmpty && feedEmpty.isConnected) {
        feedEmpty.textContent = "Could not load recent changes. ";
        feedEmpty.append(retryButton(() => loadChanges()));
      }
    }
  }

  // One commit is selected at a time, whether it was picked in the feed or in a note's history.
  function selectItem(li, path, commit) {
    document.querySelectorAll(".item.active, .history .commit.active").forEach((e) => e.classList.remove("active"));
    li.classList.add("active");
    showDiff(path, commit);
    revealPane("diffHeading", li);
  }

  // Shared by the feed and a note's history: diff a commit against its parent.
  // Only the latest request may render, so a slow earlier diff can't overwrite a newer one.
  let diffSeq = 0;
  async function showDiff(path, commit) {
    const seq = ++diffSeq;
    $("diff").setAttribute("aria-busy", "true");
    const render = (text, added) => { if (seq === diffSeq) renderDiff(text, added); };
    const where = path + " @ " + commit.slice(0, 8);
    hideRevert();
    $("diffPath").textContent = where;
    $("diff").setAttribute("aria-label", "Diff of " + where);
    render("loading…");
    try {
      const url = `${base}/api/v1/file/diff?path=${encodeURIComponent(path)}` +
        `&from=${encodeURIComponent(commit + "~1")}&to=${encodeURIComponent(commit)}`;
      const r = await api(url);
      if (r.ok) {
        const j = await r.json();
        render(j.diff && j.diff.trim() ? j.diff : "(no textual change)");
        // A commit that deleted the note holds no version of it to restore. Content lines start with +, - or a space.
        if (!/^deleted file mode /m.test(j.diff || "")) showRevert(seq, path, commit);
      } else {
        // first commit of the file → no parent; show the content as freshly added
        const rev = await api(`${base}/api/v1/file/revision?path=${encodeURIComponent(path)}&revision=${encodeURIComponent(commit)}`);
        if (rev.ok) {
          const j = await rev.json();
          render(j.content.split("\n").map((l) => "+" + l).join("\n"), true);
          showRevert(seq, path, commit);
        } else {
          render("(diff unavailable)");
        }
      }
    } catch (e) {
      console.error("diff failed", e);
      if (seq === diffSeq) {
        $("diff").textContent = "Could not load this diff. ";
        $("diff").append(retryButton(() => showDiff(path, commit)));
      }
    } finally {
      if (seq === diffSeq) $("diff").removeAttribute("aria-busy");
    }
  }

  // "Restore this version": POST /api/v1/file/revert writes the note as it was at the shown commit
  // back as a new commit (history is kept). expectedRevision is the live blob captured when the diff was shown,
  // so an edit made while the user was reading the diff is a 409, never silently overwritten.
  let revertTarget = null;
  async function showRevert(seq, path, commit) {
    const engine = base, vault = vaultId;
    const current = () => seq === diffSeq && base === engine && vaultId === vault;
    if (!current()) return;
    let expectedRevision = null;
    try {
      const cur = await api(`${engine}/api/v1/file?path=${encodeURIComponent(path)}`);
      if (cur.ok) expectedRevision = (await cur.json()).revision;
      else if (cur.status !== 404) return; // the live state is unknown: offer no restore rather than guess
    } catch (e) {
      return;
    }
    if (!current()) return;
    revertTarget = { engine, vault, path, commit, expectedRevision };
    $("revertBtn").hidden = false;
  }
  // Hidden (and its target dropped) whenever another diff opens, a diff fails, or the engine changes,
  // so the button can only ever restore the version currently on screen.
  function hideRevert() {
    revertTarget = null;
    $("revertBtn").hidden = true;
  }
  $("revertBtn").addEventListener("click", async () => {
    if (!revertTarget || revertTarget.engine !== base || revertTarget.vault !== vaultId) return;
    const { engine, vault, path, commit, expectedRevision } = revertTarget;
    const btn = $("revertBtn");
    btn.disabled = true;
    try {
      const r = await api(`${engine}/api/v1/file/revert`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ path, revision: commit, expectedRevision }),
      });
      if (base !== engine || vaultId !== vault) return;
      if (r.ok) {
        hideRevert(); // the live revision it was armed with is gone; reopen the diff to restore again
        $("diffPath").textContent = `${path} restored to the version at ${commit.slice(0, 8)}`;
        openNote(path);
      } else if (r.status === 409) {
        $("diffPath").textContent = "This note changed since this version was shown; reopen the diff and try again.";
      } else if (r.status === 401) {
        $("diffPath").textContent = "This engine needs your API key to restore a version.";
      } else if (r.status === 403) {
        $("diffPath").textContent = "You have read-only access, so you cannot restore this version.";
      } else if (r.status === 404) {
        $("diffPath").textContent = "That version is not available.";
      } else {
        const msg = await errorText(r, "restore failed");
        if (base !== engine || vaultId !== vault) return;
        $("diffPath").textContent = msg;
      }
    } catch (err) {
      if (base !== engine || vaultId !== vault) return;
      $("diffPath").textContent = "restore failed: " + err;
    } finally {
      btn.disabled = false;
    }
  });

  // A Retry button for a pane whose request threw (engine unreachable, network down).
  function retryButton(onRetry) {
    return linkButton("Retry", () => onRetry());
  }

  function renderDiff(text, added) {
    // The pane head already names the file and commit, so git's own header lines are noise.
    const lines = text.split("\n").filter((l) => !l.startsWith("diff --git ") && !l.startsWith("index "));
    const out = lines.map((line) => {
      const c = esc(line);
      if (line.startsWith("@@")) return `<span class="hunk">${c}</span>`;
      if (line.startsWith("+") && !line.startsWith("+++")) return `<span class="add">${c}</span>`;
      if (line.startsWith("-") && !line.startsWith("---")) return `<span class="del">${c}</span>`;
      if (line.startsWith("diff ") || line.startsWith("index ") || line.startsWith("+++") || line.startsWith("---"))
        return `<span class="meta">${c}</span>`;
      return c;
    }).join("\n");
    $("diff").innerHTML = out;
  }

  // ── search ────────────────────────────────────────────────────────────
  const searchStatus = $("searchStatus");
  const searchResults = $("searchResults");

  function splitTags(s) {
    return s.split(",").map((t) => t.trim().replace(/^#/, "")).filter(Boolean);
  }

  // Only the latest search may render, so a slow earlier response can't overwrite newer results.
  let searchSeq = 0;
  const SEARCH_LIMIT = 20;
  // Whether revoked, superseded, expired and provisional notes are shown; for the current search only.
  let showHidden = false;
  // The search the status line and results describe. The form may since hold unsubmitted edits.
  let currentSearch = null;

  // Replacing the status text removes a clicked button: put dropped focus back, unless the person moved it.
  function restoreSearchFocus(hadFocus) {
    if (!hadFocus || document.activeElement !== document.body) return;
    (searchStatus.querySelector("button") || $("searchQuery")).focus();
  }

  // `repeat` runs the current search again instead of reading the form.
  async function runSearch(e, repeat) {
    if (e) {
      e.preventDefault();
      showHidden = false;
    }
    const seq = ++searchSeq;
    const search = repeat && currentSearch ? currentSearch : {
      q: $("searchQuery").value.trim(),
      mode: $("searchMode").value,
      tags: splitTags($("searchTags").value),
      pathPrefix: $("searchPath").value.trim(),
    };
    // Another query or filter is a new search, however it was started; another mode alone is not.
    const target = (s) => JSON.stringify([s.q, s.tags, s.pathPrefix]);
    if (currentSearch && target(search) !== target(currentSearch)) showHidden = false;
    currentSearch = search;
    const { q, mode, tags, pathPrefix } = search;
    if (!q && !tags.length && !pathPrefix) {
      searchStatus.textContent = "type a query or pick a tag";
      searchResults.innerHTML = "";
      return;
    }
    // One `tags` parameter per tag; q is left out when blank (filter-only browse).
    const parts = [];
    if (q) parts.push("q=" + encodeURIComponent(q));
    parts.push("mode=" + encodeURIComponent(mode), "limit=" + SEARCH_LIMIT);
    tags.forEach((t) => parts.push("tags=" + encodeURIComponent(t)));
    if (pathPrefix) parts.push("pathPrefix=" + encodeURIComponent(pathPrefix));
    const withHidden = showHidden;
    if (withHidden) parts.push("includeAll=true");
    const hadFocus = searchStatus.contains(document.activeElement);
    searchStatus.textContent = "searching…";
    try {
      const r = await api(`${base}/api/v1/search?${parts.join("&")}`);
      if (!r.ok) {
        let msg = "search failed (" + r.status + ")";
        try { const j = await r.json(); if (j && j.message) msg = j.message; } catch (_) {}
        if (seq !== searchSeq) return;
        searchStatus.textContent = msg;
        searchResults.innerHTML = "";
        restoreSearchFocus(hadFocus);
        return;
      }
      const j = await r.json();
      if (seq !== searchSeq) return;
      renderResults(j, withHidden);
      restoreSearchFocus(hadFocus);
    } catch (err) {
      if (seq !== searchSeq) return;
      console.error("search failed", err);
      searchStatus.textContent = "Search could not reach the engine. ";
      searchStatus.append(retryButton(() => runSearch()));
      searchResults.innerHTML = "";
      restoreSearchFocus(hadFocus);
    }
  }

  function renderResults(j, withHidden) {
    const hits = j.hits || [];
    const mode = String(j.mode || "").toLowerCase();
    let status = `${hits.length} result${hits.length === 1 ? "" : "s"} · ${mode}`;
    // A failed query embed in semantic mode has no keyword leg to fall back on, so only claim
    // keyword results when there are some.
    if ((j.degraded || []).includes("semantic"))
      status += " · semantic unavailable" + (hits.length ? " — showing keyword results" : "");
    // `withheld` (reason → count) is left out when nothing was hidden.
    const withheld = Object.entries(j.withheld || {});
    const hidden = withheld.reduce((sum, [, n]) => sum + n, 0);
    searchStatus.textContent = status;
    if (hidden > 0) {
      const reasons = withheld.map(([reason, n]) => `${n} ${reason}`).join(", ");
      searchStatus.append(` · ${hidden} hidden (${reasons}) `, linkButton("Show hidden", () => {
        showHidden = true;
        runSearch(null, true);
      }));
    }
    if (withHidden) {
      // Hidden notes compete for the same places as the others: a full list may have left some out.
      const cut = hits.length >= SEARCH_LIMIT ? `(top ${SEARCH_LIMIT} matches only) ` : "";
      searchStatus.append(" · including hidden notes " + cut, linkButton("Hide them", () => {
        showHidden = false;
        runSearch(null, true);
      }));
    }
    searchResults.innerHTML = "";
    if (!hits.length) {
      const li = document.createElement("li");
      li.className = "empty";
      li.textContent = hidden > 0 ? "No current notes match." : "No notes match.";
      searchResults.append(li);
      return;
    }
    for (const h of hits) {
      const li = document.createElement("li");
      li.className = "result";
      li.dataset.path = h.path;
      const badges =
        (h.matchedKeyword ? `<span class="badge kw">keyword</span>` : "") +
        (h.matchedSemantic ? `<span class="badge sem">semantic</span>` : "");
      const chips = (h.tags || []).map((t) =>
        `<button type="button" class="tag-chip" data-tag="${esc(t)}">#${esc(t)}</button>`).join("");
      li.innerHTML =
        `<div class="result-head"><span class="path">${esc(h.path)}</span><span class="badges">${badges}</span></div>` +
        (h.heading ? `<div class="heading">${esc(h.heading)}</div>` : "") +
        `<div class="snippet">${esc(h.snippet || "")}</div>` +
        (chips ? `<div class="chips">${chips}</div>` : "");
      activatable(li, (ev) => {
        const chip = ev.target.closest(".tag-chip");
        if (chip) {
          ev.stopPropagation();
          $("searchTags").value = chip.dataset.tag;
          showHidden = false;
          runSearch();
          return;
        }
        document.querySelectorAll(".result.active, .rule-item.active, .browse-file.active").forEach((x) => x.classList.remove("active"));
        li.classList.add("active");
        openNote(h.path, li);
      });
      searchResults.append(li);
    }
  }

  // Only the latest opened note may render, so a slow earlier note can't overwrite (or append its
  // history to) the one the user picked last.
  let noteSeq = 0;
  async function openNote(path, from) {
    const seq = ++noteSeq;
    noteTarget = null;
    $("noteCopy").hidden = true;
    $("noteCopyMsg").textContent = "";
    const p = encodeURIComponent(path);
    $("note").classList.remove("hidden");
    revealPane("noteHeading", from);
    $("notePath").textContent = path;
    $("noteContent").setAttribute("aria-label", "Note " + path);
    renderExclusions([]);
    $("noteMeta").textContent = "";
    $("noteContent").textContent = "loading…";
    $("noteContent").setAttribute("aria-busy", "true");
    const history = $("noteHistory");
    history.innerHTML = "";
    $("noteLinks").textContent = "";
    $("noteLinks").hidden = true;
    resetRetire();
    resetRecalls();
    loadNoteLinks(path, seq); // not awaited: slow or failed links must not hold back the note
    try {
      const [fr, hr] = await Promise.all([
        api(`${base}/api/v1/file?path=${p}`),
        api(`${base}/api/v1/file/history?path=${p}&max=50`),
      ]);
      const f = fr.ok ? await fr.json() : null;
      const h = hr.ok ? await hr.json() : null;
      if (seq !== noteSeq) return;
      if (f) {
        $("noteContent").textContent = f.content;
        renderExclusions(f.recallExclusions);
        const by = f.lastModifiedBy;
        if (by) $("noteMeta").textContent = "last modified by " + (by.agent ? `${by.agent} (${by.name})` : by.name);
        armRetire(path, f);
        $("noteCopy").hidden = false;
      } else {
        $("noteContent").textContent = fr.status === 404
          ? "This note is not in this vault. It may have been moved, renamed or deleted."
          : "(note unavailable)";
      }
      for (const c of (h && h.commits) || []) {
        const li = document.createElement("li");
        li.className = "commit";
        // History spans days, so show the date too (the live feed's time-of-day is not enough).
        const when = new Date(c.epochSeconds * 1000).toLocaleString([], {
          year: "numeric", month: "short", day: "numeric", hour: "2-digit", minute: "2-digit",
        });
        li.innerHTML =
          `<span class="mono sha">${esc(c.commit.slice(0, 8))}</span>` +
          `<span class="agent ${colorFor(c.agent || c.author)}">${esc(c.agent || c.author)}</span>` +
          `<span class="when">${esc(when)}</span>` +
          `<span class="msg">${esc(c.message)}</span>`;
        activatable(li, () => selectItem(li, path, c.commit));
        history.append(li);
      }
    } catch (err) {
      console.error("note failed", err);
      if (seq === noteSeq) {
        $("noteContent").textContent = "Could not load this note. ";
        $("noteContent").append(retryButton(() => openNote(path)));
      }
    } finally {
      if (seq === noteSeq) $("noteContent").removeAttribute("aria-busy");
    }
  }

  // DOM calls and textContent only: the replacement's name is frontmatter, which is untrusted.
  function renderExclusions(list) {
    const labels = {
      private: "private note",
      session: "captured session",
      messy: "draft under messy/",
      revoked: "revoked",
      provisional: "waiting for review (provisional)",
    };
    const entries = document.createElement("ul");
    for (const x of list || []) {
      const li = document.createElement("li");
      if (x.reason === "superseded") {
        li.append("superseded by ");
        if (x.supersededByPath) li.append(linkButton(x.supersededByPath, () => openLinkedNote(x.supersededByPath)));
        else li.append(`${x.supersededBy} (not found in this vault, or several notes share the name)`);
      } else if (x.reason === "expired") {
        li.textContent = x.expiredAt ? `expired on ${x.expiredAt.split("T")[0]}` : "expired";
      } else {
        li.textContent = labels[x.reason] || x.reason;
      }
      entries.append(li);
    }
    const box = $("noteExclusions");
    box.textContent = "";
    box.hidden = !entries.childElementCount;
    if (!box.hidden) box.append("Left out of default recall:", entries);
  }

  async function loadNoteLinks(path, seq) {
    try {
      const r = await api(`${base}/api/v1/file/links?path=${encodeURIComponent(path)}`);
      if (seq !== noteSeq) return;
      if (!r.ok) throw new Error("HTTP " + r.status);
      const j = await r.json();
      if (seq !== noteSeq) return;
      renderNoteLinks(path, j);
    } catch (err) {
      if (seq !== noteSeq) return;
      console.error("note links failed", err);
      const box = $("noteLinks");
      box.textContent = "Could not load linked notes. ";
      box.append(retryButton(() => loadNoteLinks(path, seq)));
      box.hidden = false;
    }
  }

  // DOM calls and textContent only: link targets and field names are note text, which is untrusted.
  function renderNoteLinks(path, j) {
    // A link is the note it resolves to, or else its target without the #heading.
    const keyOf = ({ target, resolved }) => resolved || target.split("#")[0];
    const elsewhere = (link) => !link.target.startsWith("#") && keyOf(link) !== path;
    const once = (items, idOf) => [...new Map(items.map((item) => [idOf(item), item])).values()];
    const relations = once((j.relations || []).filter(elsewhere), (l) => JSON.stringify([l.relation, keyOf(l)]));
    const namedBy = once((j.relatedFrom || []).filter((f) => f.path !== path), (f) => JSON.stringify([f.relation, f.path]));
    const related = new Set(relations.map(keyOf));
    const outlinks = once((j.outlinks || []).filter((l) => elsewhere(l) && !related.has(keyOf(l))), keyOf);
    const namers = new Set(namedBy.map((f) => f.path));
    const backlinks = [...new Set(j.backlinks || [])].filter((p) => p !== path && !namers.has(p));
    const otherVaults = [...new Set(j.crossVaultBacklinks || [])];

    const toTarget = (l) => (l.resolved ? { note: l.resolved } : { text: l.target, missing: true });
    const groups = [
      ["Relations", relations.map((l) => ({ badge: l.relation, ...toTarget(l) }))],
      ["Named by", namedBy.map((f) => ({ badge: f.relation, note: f.path }))],
      ["Links to", outlinks.map(toTarget)],
      // Another vault's note is text only: opening it would need a vault switch.
      ["Linked from", [...backlinks.map((p) => ({ note: p })), ...otherVaults.map((id) => ({ text: id }))]],
    ];

    const LIMIT = 50;
    const el = (tag, text, className = "") => {
      const node = document.createElement(tag);
      node.textContent = text;
      node.className = className;
      return node;
    };
    const box = $("noteLinks");
    box.textContent = "";
    for (const [title, rows] of groups) {
      if (!rows.length) continue;
      const list = document.createElement("ul");
      for (const row of rows.slice(0, LIMIT)) {
        const li = document.createElement("li");
        if (row.badge) li.append(el("span", row.badge, "badge"), " ");
        li.append(row.note ? linkButton(row.note, () => openLinkedNote(row.note)) : row.text);
        if (row.missing) li.append(" ", el("span", "not found in this vault", "muted"));
        list.append(li);
      }
      if (rows.length > LIMIT) list.append(el("li", `and ${rows.length - LIMIT} more`, "muted"));
      box.append(el("h3", title), list);
    }
    box.hidden = !box.childElementCount;
  }

  // GET /api/v1/audit/recalls is admin-only and reads the whole audit log, so it loads only on a press.
  function resetRecalls() {
    $("recallResult").textContent = "";
    $("recallResult").hidden = true;
    $("recallLoad").disabled = false;
  }

  async function loadRecalls(path, seq) {
    const box = $("recallResult");
    $("recallLoad").disabled = true;
    box.textContent = "loading…";
    box.hidden = false;
    try {
      const r = await api(`${base}/api/v1/audit/recalls?path=${encodeURIComponent(path)}`, { cache: "no-store" });
      if (seq !== noteSeq) return;
      if (r.status === 401) { resetRecalls(); showLocked(); return; }
      if (r.status === 403) {
        box.textContent = "Admin key needed. Only engine admins can see who received a note; enter an admin API key above. ";
        box.append(keyButton());
        return;
      }
      if (!r.ok) throw new Error("HTTP " + r.status);
      const j = await r.json();
      if (seq !== noteSeq) return;
      renderRecalls(j);
    } catch (err) {
      if (seq !== noteSeq) return;
      console.error("recall trail failed", err);
      box.textContent = "Could not load who received this note. ";
      box.append(retryButton(() => loadRecalls(path, seq)));
    } finally {
      if (seq === noteSeq) $("recallLoad").disabled = false;
    }
  }

  // textContent only: agent ids are not ours.
  function renderRecalls(j) {
    const line = (tag, text, className = "") => {
      const node = document.createElement(tag);
      node.textContent = text;
      node.className = className;
      return node;
    };
    const at = (iso) => new Date(iso).toLocaleString();
    const box = $("recallResult");
    box.textContent = "";
    const agents = j.agents || [];
    if (agents.length) {
      const list = document.createElement("ul");
      for (const a of agents) {
        const times = a.count === 1 ? "1 time" : `${a.count} times`;
        const li = document.createElement("li");
        li.append(line("span", a.agentId, "agent " + colorFor(a.agentId)), ` first ${at(a.firstAt)}, last ${at(a.lastAt)}, ${times}`);
        list.append(li);
      }
      box.append(list);
    } else {
      box.append(line("p", "No delivery of this note is recorded."));
    }
    const since = j.recordedSince ? `Recorded since ${at(j.recordedSince)}.` : "Nothing has been recorded yet.";
    box.append(line("p", `${since} Only context_pack deliveries are recorded.`, "muted"));
    if (j.skipped > 0) box.append(line("p", `Unreadable log lines skipped: ${j.skipped}.`, "muted"));
  }

  $("recallLoad").addEventListener("click", () => loadRecalls($("notePath").textContent, noteSeq));

  // No source row, so "Back to results" still returns to where the reader started. openNote removes
  // the clicked button, so focus moves to the note's heading.
  function openLinkedNote(path) {
    document.querySelectorAll(".result.active, .rule-item.active, .browse-file.active").forEach((x) => x.classList.remove("active"));
    openNote(path);
    $("noteHeading").focus({ preventScroll: true });
  }

  // ── note links ────────────────────────────────────────────────────────
  // A #note=<path>&vault=<id> link opens a note. It carries no key: the reader needs their own access.
  let noteTarget = null; // { path, vault } from a link, not opened yet
  let noteTargetShown = false; // whether its "not available" message was scrolled to, once per link
  let vaultSettled = false; // the engine accepted us and the vault is chosen

  function readNoteLink() {
    if (!location.hash.startsWith("#note=")) {
      noteTarget = null;
      return;
    }
    noteTarget = null;
    noteTargetShown = false;
    const [rawPath, ...rest] = location.hash.slice("#note=".length).split("&");
    const rawVault = rest.find((part) => part.startsWith("vault="));
    try {
      const path = decodeURIComponent(rawPath);
      const vault = rawVault ? decodeURIComponent(rawVault.slice("vault=".length)) : "";
      if (path) noteTarget = { path, vault };
    } catch (_) {}
  }
  window.addEventListener("hashchange", () => { readNoteLink(); followNoteLink(); });
  // As for a review link: a late connect must not take focus from someone typing.
  document.addEventListener("input", (ev) => { if (!ev.target.closest(".bar")) noteTarget = null; });

  // In place of a note that cannot be asked for.
  function showNoteMessage(path, text) {
    noteSeq++;
    $("note").classList.remove("hidden");
    // The target is kept, so each reconnect comes back here: only the first time may move scroll and focus.
    if (!noteTargetShown) revealPane("noteHeading");
    noteTargetShown = true;
    $("notePath").textContent = path;
    $("noteContent").setAttribute("aria-label", "Note " + path);
    $("noteContent").textContent = text;
    $("noteContent").removeAttribute("aria-busy");
    renderExclusions([]);
    $("noteMeta").textContent = "";
    $("noteHistory").textContent = "";
    $("noteLinks").textContent = "";
    $("noteLinks").hidden = true;
    $("noteCopy").hidden = true;
    $("noteCopyMsg").textContent = "";
    resetRetire();
    resetRecalls();
    $("recallLoad").disabled = true; // the next openNote enables it
  }

  function followNoteLink() {
    if (!noteTarget || wasOnline !== true || !vaultSettled) return;
    // Taking focus from a half-typed URL or key would commit it. Kept: committing it connects again.
    if (document.activeElement?.closest(".bar") &&
      (endpointEl.value.trim().replace(/\/$/, "") !== base || keyEl.value.trim() !== apiKey)) return;
    const { path, vault } = noteTarget;
    // Without a vault list (its request failed) the vault in use may still be the linked one.
    if (vault && vault !== vaultId && !vaults.some((v) => v.id === vault)) {
      showNoteMessage(path, vaults.length
        ? "The vault of this link is not available with this key or on this engine."
        : "This engine gave no list of vaults, so the vault of this link could not be checked. Reload the page to try again.");
      return; // kept: another key may open it
    }
    if (vault && vault !== vaultId) {
      // The picker's own handler asks about unsaved work, resets and reloads.
      $("vaultPicker").value = vault;
      $("vaultPicker").dispatchEvent(new Event("change"));
      if (vaultId !== vault) {
        noteTarget = null;
        return;
      }
    }
    noteTarget = null;
    openLinkedNote(path);
  }

  // Origin and path of the engine that holds the note: no user info, query or old hash.
  function noteLink(path) {
    const url = new URL(base, location.href);
    return url.origin + url.pathname.replace(/\/*$/, "/") +
      "#note=" + encodeURIComponent(path).replace(/%2F/g, "/") +
      (vaultId ? "&vault=" + encodeURIComponent(vaultId) : "");
  }

  $("noteCopy").addEventListener("click", async () => {
    const link = noteLink($("notePath").textContent), seq = noteSeq;
    try {
      await navigator.clipboard.writeText(link);
      if (seq === noteSeq) $("noteCopyMsg").textContent = "Link copied.";
    } catch (_) {
      // No clipboard over plain http on a LAN, or it refused.
      window.prompt("Copy this link:", link);
    }
  });

  // ── retire ────────────────────────────────────────────────────────────
  // Retiring an active memory is the review decline action, sent with the revision on screen. It is
  // offered only for notes that Recently decided lists afterwards, so it can be reopened here. The
  // engine stays the final judge.
  const MEMORY_TYPES = ["policy", "preference", "fact", "episode", "procedure"];
  let retireTarget = null; // { engine, vault, path, revision, type, eligible } of the note on screen

  // Top-level frontmatter values, lower-cased, without quotes or trailing comments.
  function frontmatterValues(content) {
    const values = Object.create(null);
    for (const line of splitNote(content).head.split(/\r?\n/)) {
      const m = line.match(/^([A-Za-z_][A-Za-z0-9_-]*)\s*:(.*)$/);
      if (!m) continue;
      const raw = m[2].trim();
      const quoted = raw.match(/^(["'])(.*?)\1/);
      values[m[1]] = (quoted ? quoted[2] : raw.replace(/(^|\s)#.*$/, "")).trim().toLowerCase();
    }
    return values;
  }

  function canRetire(path, meta) {
    if (path.startsWith("messy/sessions/") || path.startsWith(".trash/")) return false;
    const active = meta.status === "active" || (!meta.status && MEMORY_TYPES.includes(meta.type));
    if (!active || meta.superseded_by || meta.supersededBy || meta.private === "true") return false;
    return !["expires_at", "expiresAt", "expires"].some((k) => Date.parse((meta[k] || "").toUpperCase()) < Date.now());
  }

  function armRetire(path, file) {
    const meta = frontmatterValues(file.content);
    retireTarget = {
      engine: base, vault: vaultId, path, revision: file.revision, type: meta.type, eligible: canRetire(path, meta),
    };
    $("noteRetire").hidden = !retireTarget.eligible;
  }

  function setRetireBusy(busy) {
    $("noteRetireConfirm").disabled = busy;
    $("noteRetireCancel").disabled = busy;
  }

  function resetRetire() {
    retireTarget = null;
    $("noteRetire").hidden = true;
    $("noteRetireForm").hidden = true;
    $("noteRetireText").textContent = "";
    $("noteRetireReason").value = "";
    $("noteRetireMsg").textContent = "";
    setRetireBusy(false);
  }

  function showRetire(path, reason) {
    const target = retireTarget;
    if (!target || target.path !== path || target.engine !== base || target.vault !== vaultId) return;
    if (!target.eligible) {
      $("noteRetireMsg").textContent = "This note cannot be retired here.";
      return;
    }
    // A near match of a declined procedure is let through: only the same text is refused.
    const refused = target.type === "procedure"
      ? " Agents cannot store the same text again through remember."
      : MEMORY_TYPES.includes(target.type)
        ? " Agents cannot store it again through remember, even in slightly different words."
        : "";
    $("noteRetireText").textContent = "Retiring hides this memory from recall at once. It stays in git, " +
      "is listed under Recently decided and can be reopened there." + refused;
    $("noteRetireMsg").textContent = "";
    if (reason !== undefined) $("noteRetireReason").value = reason;
    $("noteRetireForm").hidden = false;
    // Leave focus alone if the person has moved to another control while the note loaded.
    const at = document.activeElement;
    const fromRule = at && at.matches("[data-rule-retire]") && at.closest(".rule-item").dataset.path === path;
    if (!at || at === document.body || at === $("noteHeading") || at === $("noteRetireBtn") || fromRule) {
      $("noteRetireReason").focus();
    }
  }

  async function submitRetire() {
    const target = retireTarget;
    if (!target || target.engine !== base || target.vault !== vaultId) return;
    const { path, revision, engine, vault } = target;
    const reason = $("noteRetireReason").value;
    const moved = () => base !== engine || vaultId !== vault;
    const stillOpen = () => $("notePath").textContent === path;
    const say = (text) => {
      reviewMsg.textContent = `${path}: ${text}`;
      if (stillOpen()) $("noteRetireMsg").textContent = text;
    };
    setRetireBusy(true);
    try {
      const r = await postReview(path, "decline", revision, reason);
      // The engine or vault was switched mid-request: this answer belongs to the previous one.
      if (moved()) return;
      if (r.ok) {
        reviewMsg.textContent = `${path} → revoked`;
        loadReview();
        if (!stillOpen()) return;
        await openNote(path);
        if (moved()) return;
        if (!stillOpen()) return;
        $("noteRetireMsg").textContent = "Retired. It is under Recently decided, where you can reopen it.";
        $("noteHeading").focus({ preventScroll: true });
        return;
      }
      if (r.status === 409 || r.status === 403) {
        const j = await r.json().catch(() => null);
        if (moved()) return;
        if (r.status === 409 && j && j.error === "superseded" && j.message) {
          say(j.message);
        } else if (r.status === 409) {
          say("This note changed since it was opened.");
          if (stillOpen()) {
            $("noteRetireMsg").append(" ", linkButton("Reload", async () => {
              const typed = $("noteRetireReason").value;
              await openNote(path);
              showRetire(path, typed);
            }));
          }
        } else if (r.status === 403 && j && j.error === "not_approver" && j.message) {
          say(j.message);
        } else {
          say("This engine needs a writer or admin to retire memories.");
        }
      } else if (r.status === 401) {
        say("An API key is needed to retire a memory.");
      } else {
        const text = await errorText(r, "retire failed");
        if (moved()) return;
        say(text);
      }
    } catch (err) {
      if (moved()) return;
      say("Retire failed: " + err);
    }
    if (retireTarget === target) setRetireBusy(false);
  }

  $("noteRetireBtn").addEventListener("click", () => {
    if (retireTarget) showRetire(retireTarget.path);
  });
  $("noteRetireCancel").addEventListener("click", () => {
    $("noteRetireForm").hidden = true;
    $("noteRetireReason").value = "";
    $("noteRetireMsg").textContent = "";
    $("noteRetireBtn").focus();
  });
  $("noteRetireConfirm").addEventListener("click", submitRetire);

  // ── memory review ─────────────────────────────────────────────────────
  // The queue (GET /api/v1/memory/review) lists only provisional or needs-review memories, so a row
  // that was approved or declined here drops out of it. Such rows are kept in `reviewed` (this
  // session only) with the returned status and revision, so the person can still Reopen them.
  const reviewList = $("reviewList");
  const reviewMsg = $("reviewMsg");
  const reviewed = new Map(); // path → { item, status, revision }
  const reviewItems = new Map(); // path → item, from the last list
  const reviewBusy = new Set(); // paths with a review request in flight
  const reviewSelected = new Map(); // path → the revision listed when it was ticked
  const reviewReasons = new Map(); // path → the reason typed in its row, not yet sent
  let bulkRunning = false; // a batch is posting; list reloads wait for it
  let bulkSeq = 0; // a new engine or key abandons the running batch
  let openReview = null; // path of the expanded row
  let reviewDetail = null; // { path, revision, node, … } for the text on screen, null until loaded
  const reviewEdits = new Map(); // path → { revision, text }, unsaved corrections; text is null until typed
  let reviewEditView = null; // { path, focused, … } to give the editor once it is drawn
  let reviewDetailSeq = 0; // only the latest load may render
  let reviewNotice = ""; // shown in the open row after the memory changed under the reader
  let reviewTotal = 0; // waiting memories in the queue, of which reviewItems holds the loaded ones

  // Filters over the loaded rows. keys: the values a memory matches; "" stands for a missing one.
  const REVIEW_FILTERS = {
    agent: { id: "reviewFilterAgent", keys: (it) => [it.agent || it.author || ""], label: (k) => k || "no agent recorded" },
    type: { id: "reviewFilterType", keys: (it) => [it.type || ""], label: (k) => k || "no type" },
    folder: {
      id: "reviewFilterFolder",
      // Every ancestor, so a parent folder includes its subfolders.
      keys: (it) => {
        const parts = it.path.split("/").slice(0, -1);
        return parts.length ? parts.map((_, i) => parts.slice(0, i + 1).join("/")) : [""];
      },
      label: (k) => k || "vault root",
    },
    cause: {
      id: "reviewFilterCause",
      keys: (it) => {
        const codes = new Set((Array.isArray(it.reviewCauses) ? it.reviewCauses : []).map((c) => c.split(":")[0]));
        return codes.size ? [...codes] : [""];
      },
      label: (k) => (k ? causeText(k) : "no reason recorded"),
    },
  };
  const reviewFilter = { agent: null, type: null, folder: null, cause: null }; // null: any

  function reviewShown(it) {
    return Object.entries(REVIEW_FILTERS).every(([name, f]) =>
      reviewFilter[name] === null || f.keys(it).includes(reviewFilter[name]));
  }

  function visibleReviewItems() {
    return [...reviewItems.values()].filter((it) => !reviewed.has(it.path) && reviewShown(it));
  }

  function resetReviewFilter() {
    for (const name of Object.keys(reviewFilter)) reviewFilter[name] = null;
  }

  // A hidden row is never left ticked: a batch decides only on what is on screen.
  function untickHidden() {
    let count = 0;
    for (const path of [...reviewSelected.keys()]) {
      const it = reviewItems.get(path);
      if (it && !reviewShown(it)) { reviewSelected.delete(path); count++; }
    }
    return count;
  }

  function closeHiddenReviewRow() {
    const it = openReview && reviewItems.get(openReview);
    if (it && !reviewShown(it)) closeReviewRow();
  }

  // Later, Reopen and a saved correction are themselves the latest change, so an agent filter can hide the row.
  function sayHidden(paths) {
    const hidden = paths.filter((path) => reviewItems.has(path) && !reviewShown(reviewItems.get(path))).length;
    if (hidden) reviewMsg.textContent += ` (${paths.length === 1 ? "" : hidden + " "}now hidden by the filters)`;
  }

  // DOM calls and textContent only: agent names, types and folders are untrusted.
  function syncReviewFilter() {
    for (const [name, f] of Object.entries(REVIEW_FILTERS)) {
      const chosen = reviewFilter[name];
      const keys = new Set([...reviewItems.values()].flatMap(f.keys));
      // A chosen value that left the queue stays, so the filter never widens by itself.
      if (chosen !== null) keys.add(chosen);
      // "=" keeps a missing value ("") apart from "any".
      const options = [...keys].sort().map((k) => ["=" + k, f.label(k)]);
      const select = $(f.id);
      const drawn = JSON.stringify(options);
      // Redrawn only on a change, so a live reload does not close an open dropdown.
      if (select.dataset.options !== drawn) {
        select.dataset.options = drawn;
        select.length = 1; // the "any" option
        for (const [value, text] of options) {
          const option = document.createElement("option");
          option.value = value;
          option.textContent = text;
          select.append(option);
        }
      }
      select.value = chosen === null ? "" : "=" + chosen;
    }
    const set = Object.values(reviewFilter).some((v) => v !== null);
    $("reviewFilters").hidden = !reviewItems.size;
    $("reviewFilterClear").hidden = !set;
    let note = "";
    if (set && reviewItems.size) {
      note = `Showing ${visibleReviewItems().length} of ${reviewItems.size} loaded.`;
      if (reviewTotal > reviewItems.size) {
        note += ` The filters cover only the ${reviewItems.size} loaded of ${reviewTotal} waiting memories; ` +
          "more load as these are decided.";
      }
    }
    // Only on a change, so it is not announced again.
    if ($("reviewFilterNote").textContent !== note) $("reviewFilterNote").textContent = note;
  }

  // A filter change: no new queue request.
  function redrawReview() {
    const view = reviewView();
    closeHiddenReviewRow();
    const unticked = untickHidden();
    if (unticked) {
      reviewMsg.textContent = `${unticked} selected ${unticked === 1 ? "memory is" : "memories are"} hidden by the filters and ${unticked === 1 ? "was" : "were"} unticked`;
    }
    syncReviewFilter();
    syncReviewBulk();
    drawReviewRows();
    restoreReviewRow(view);
    reviewList.scrollTop = 0;
  }

  for (const [name, f] of Object.entries(REVIEW_FILTERS)) {
    $(f.id).addEventListener("change", (ev) => {
      reviewFilter[name] = ev.target.value ? ev.target.value.slice(1) : null;
      redrawReview();
    });
  }
  $("reviewFilterClear").addEventListener("click", () => {
    resetReviewFilter();
    redrawReview();
    $("reviewFilterAgent").focus(); // the Clear button is hidden now
  });

  // The date "Later" sets a memory aside until, one for the rows and the batch. The engine counts UTC days.
  const laterDate = $("reviewLaterDate");
  const utcDay = (days) => new Date(Date.now() + days * 86400000).toISOString().slice(0, 10);
  function syncLaterDate() {
    laterDate.min = utcDay(1);
    laterDate.max = utcDay(365);
  }
  syncLaterDate();
  laterDate.value = utcDay(7);

  // The picked date, or "" with a message when it cannot be used. An invalid typed date has an empty value.
  function laterUntil() {
    const until = laterDate.value;
    if (until && until >= utcDay(1) && until <= utcDay(365)) return until;
    reviewMsg.textContent = "Pick a “Later until” date from tomorrow up to 365 days ahead.";
    return "";
  }

  let reviewSeq = 0;
  let reviewTimer = null;
  let reviewTarget = null; // path from a #review=<path> link, not opened yet
  let reviewTargetMsg = ""; // the last "not in the list" message, taken back once the row opens
  let reviewTargetShown = false; // whether that message was scrolled to, once per link

  // "#review" alone is the jump bar's link; its other links go to another pane, so a waiting target is dropped.
  function readReviewLink() {
    if (!location.hash.startsWith("#review=")) {
      if (location.hash !== "#review") reviewTarget = null;
      return;
    }
    reviewTargetShown = false;
    try { reviewTarget = decodeURIComponent(location.hash.slice("#review=".length)); } catch (_) {}
  }
  window.addEventListener("hashchange", () => { readReviewLink(); loadReview(); });
  // A late reload must not take focus from someone typing. The header's key and vault fields help the link open.
  document.addEventListener("input", (ev) => { if (!ev.target.closest(".bar")) reviewTarget = null; });

  // Only opens the linked row; deciding stays with the person.
  function followReviewLink(total) {
    if (reviewTarget === null) return;
    const it = reviewItems.get(reviewTarget);
    if (it && !reviewShown(it)) {
      resetReviewFilter();
      redrawReview();
    }
    const li = it && reviewRowFor(reviewTarget);
    if (!li) {
      // Kept, so a later reload (the index catching up, a key entered, another vault picked) opens it.
      reviewTargetMsg = `${reviewTarget} is not in the list shown: it may be decided already, not indexed yet` +
        (total > reviewItems.size ? ", beyond the rows shown" : "") +
        (vaults.length > 1 ? ", or in another vault than the one picked" : "");
      reviewMsg.textContent = reviewTargetMsg;
      // Below 1500px the pane starts under the first screen. Later reloads leave the scroll position alone.
      if (!reviewTargetShown) reviewMsg.scrollIntoView({ block: "nearest" });
      reviewTargetShown = true;
      return;
    }
    reviewTarget = null;
    if (reviewMsg.textContent === reviewTargetMsg) reviewMsg.textContent = "";
    if (openReview !== it.path) {
      closeReviewRow();
      openReviewRow(li, it);
    }
    li.scrollIntoView({ block: "nearest" });
    li.querySelector("[data-review-toggle]").focus({ preventScroll: true });
  }

  const decidedBox = $("reviewDecided");
  const decidedList = $("decidedList");
  let decidedSeq = 0;

  // The pending count in the tab title lets a reviewer notice waiting items from a background tab.
  const baseTitle = document.title;
  function reviewTitle(n) { return typeof n === "number" && n > 0 ? `(${n}) ${baseTitle}` : baseTitle; }

  function scheduleReview() {
    clearTimeout(reviewTimer);
    reviewTimer = setTimeout(loadReview, 500);
  }

  async function loadReview() {
    clearTimeout(reviewTimer);
    // Each commit of a batch fires events; the batch reloads once, when it ends.
    if (bulkRunning) return;
    loadDecided();
    const seq = ++reviewSeq;
    try {
      const r = await api(`${base}/api/v1/memory/review?limit=100`, { cache: "no-store" });
      if (r.status === 401) {
        if (seq === reviewSeq) showLocked();
        return;
      }
      if (!r.ok) {
        const msg = await errorText(r, "review list failed");
        if (seq === reviewSeq) { reviewMsg.textContent = msg; $("reviewCount").textContent = ""; $("jumpReviewCount").textContent = ""; document.title = reviewTitle(0); setVaultCount(vaultId, null); }
        return;
      }
      const j = await r.json();
      if (seq === reviewSeq) { renderReview(j); followReviewLink(typeof j.total === "number" ? j.total : 0); }
    } catch (err) {
      if (seq === reviewSeq) { reviewMsg.textContent = "review list failed: " + err; $("reviewCount").textContent = ""; $("jumpReviewCount").textContent = ""; document.title = reviewTitle(0); setVaultCount(vaultId, null); }
    }
  }

  // Past decisions come from the engine, so Reopen still works after a page reload.
  async function loadDecided() {
    if (!decidedBox.open) {
      $("decidedCount").textContent = ""; // it would go stale while closed
      return;
    }
    const seq = ++decidedSeq;
    const fail = (msg) => {
      if (seq !== decidedSeq) return;
      $("decidedCount").textContent = "";
      const mark = rowFocus(decidedList);
      setPlaceholder(decidedList, msg);
      settleFocus(decidedList, mark, $("reviewRefresh"));
    };
    try {
      const r = await api(`${base}/api/v1/memory/review/decided?limit=50`, { cache: "no-store" });
      if (r.status === 401) {
        if (seq === decidedSeq) showLocked();
        return;
      }
      if (!r.ok) {
        fail(r.status === 404
          ? "This engine does not list past decisions (App API contract 0.46.0 needed)."
          : await errorText(r, "decided list failed"));
        return;
      }
      const j = await r.json();
      if (seq === decidedSeq) renderDecided(j);
    } catch (err) {
      fail("decided list failed: " + err);
    }
  }

  function renderDecided(j) {
    const items = j.items || [];
    const total = typeof j.total === "number" ? j.total : items.length;
    $("decidedCount").textContent = total > items.length ? `${total} · showing ${items.length}` : String(total);
    decidedList.removeAttribute("aria-busy");
    const mark = rowFocus(decidedList);
    if (!items.length) {
      setPlaceholder(decidedList, "No approved or declined memories.");
      settleFocus(decidedList, mark, $("reviewRefresh"));
      return;
    }
    decidedList.replaceChildren(...items.map(decidedRow));
    settleFocus(decidedList, mark, $("reviewRefresh"));
  }

  function decidedRow(it) {
    const li = document.createElement("li");
    li.className = "review-item done";
    li.dataset.path = it.path;
    const date = new Date(it.reviewedAt);
    const when = Number.isNaN(date.getTime()) ? it.reviewedAt : date.toLocaleString();
    const meta = [];
    if (it.reviewedBy) meta.push("by " + esc(it.reviewedBy));
    meta.push(esc(when));
    li.innerHTML =
      `<div class="result-head"><span class="review-title">${esc(it.title || it.path)}</span>` +
      `<span class="badges"><span class="badge done">${esc(it.status)}</span></span></div>` +
      `<div class="path">${esc(it.path)}</div>` +
      (it.excerpt ? `<div class="excerpt">${esc(it.excerpt)}</div>` : "") +
      `<div class="muted">${meta.join(" · ")}</div>` +
      (it.reviewReason ? `<div class="muted reason">reason: ${esc(it.reviewReason)}</div>` : "") +
      `<div class="review-actions"><button type="button" class="ghost" data-action="reopen" aria-label="Reopen ${esc(it.path)}">Reopen</button></div>`;
    const button = li.querySelector("button");
    button.addEventListener("click", async () => {
      if (bulkRunning || reviewBusy.has(it.path)) return;
      const engine = base, vault = vaultId;
      const mark = rowFocus(decidedList);
      button.disabled = true;
      await act(it.path, "reopen", it.revision, it, "");
      await loadDecided(); // the reload act() started is not awaited
      if (base !== engine || vaultId !== vault) return;
      const listed = [...decidedList.children].some((row) => row.dataset.path === it.path);
      if (listed) button.disabled = false; // still the drawn one when the reload failed
      settleFocus(decidedList, mark, $("reviewRefresh"));
      if (!listed && document.activeElement === document.body) decidedBox.querySelector("summary").focus();
    });
    return li;
  }

  decidedBox.addEventListener("toggle", loadDecided);

  async function errorText(r, prefix) {
    try { const j = await r.json(); if (j && j.message) return j.message; } catch (_) {}
    return `${prefix} (${r.status})`;
  }

  function renderReview(j) {
    const items = j.items || [];
    const total = typeof j.total === "number" ? j.total : items.length;
    reviewItems.clear();
    for (const i of items) reviewItems.set(i.path, i);
    // A memory back in the queue (reopened elsewhere) is shown as a queue row again.
    for (const p of [...reviewed.keys()]) if (reviewItems.has(p)) reviewed.delete(p);
    // A batch must never decide on text that changed since it was ticked.
    let unticked = 0;
    for (const [path, revision] of [...reviewSelected]) {
      if (reviewItems.get(path)?.revision !== revision) { reviewSelected.delete(path); unticked++; }
    }
    unticked += untickHidden();
    reviewTotal = total;
    syncReviewFilter();
    syncReviewBulk();
    syncLaterDate();

    $("reviewCount").textContent =
      `${total} waiting` + (total > items.length ? ` · showing ${items.length}` : "");
    document.title = reviewTitle(total);
    countSeqs.delete(vaultId); // a count request still in flight is older than this list
    setVaultCount(vaultId, total);
    $("jumpReviewCount").textContent = total ? String(total) : "";
    reviewList.removeAttribute("aria-busy");
    const view = reviewView();
    if (openReview && !reviewItems.has(openReview)) {
      if (!reviewBusy.has(openReview)) reviewMsg.textContent = `${openReview} is no longer waiting for review`;
      closeReviewRow();
    }
    const reading = openReview;
    closeHiddenReviewRow();
    if (reading && !openReview && !reviewBusy.has(reading)) { // a request in flight reports its own result
      reviewMsg.textContent = `${reading} changed and is now hidden by the filters` +
        (reviewEdits.has(reading) ? "; your correction is kept" : "");
    }
    if (unticked) {
      reviewMsg.textContent = `${unticked} selected ${unticked === 1 ? "memory" : "memories"} changed or left the queue and ${unticked === 1 ? "was" : "were"} unticked`;
    }
    if (!items.length && !reviewed.size) {
      reviewList.innerHTML = "";
      const li = document.createElement("li");
      li.className = "empty";
      li.textContent = "Nothing is waiting for review.";
      reviewList.append(li);
      settleFocus(reviewList, view.mark, $("reviewRefresh"));
      return;
    }
    drawReviewRows();
    restoreReviewRow(view);
  }

  function drawReviewRows() {
    reviewList.innerHTML = "";
    for (const it of visibleReviewItems()) reviewList.append(reviewRow(it, null));
    for (const [, done] of reviewed) {
      if (!reviewItems.size || reviewShown(done.item)) reviewList.append(reviewRow(done.item, done));
    }
    if (!reviewList.children.length) {
      const li = document.createElement("li");
      li.className = "empty";
      li.textContent = "No loaded memory matches the filters.";
      reviewList.append(li);
    }
  }

  // The engine's `reviewCauses` codes in plain words; `code:rule` shows the rule name in brackets.
  const REVIEW_CAUSES = {
    "review-required": "review is required for this type",
    "requested": "the agent asked for review",
    "extracted": "extracted from a conversation",
    "uncertain": "unclear how it relates to another memory",
    "contradiction": "contradicts another memory",
    "no-replace": "would replace a memory without permission",
    "import": "imported for review",
    "self-containment": "unclear out of context",
    "personal-data": "personal data",
    "content-rule": "content rule",
  };

  function causeText(cause) {
    const at = cause.indexOf(":");
    const code = at < 0 ? cause : cause.slice(0, at);
    if (!Object.prototype.hasOwnProperty.call(REVIEW_CAUSES, code)) return cause;
    return at < 0 ? REVIEW_CAUSES[code] : `${REVIEW_CAUSES[code]} (${cause.slice(at + 1)})`;
  }

  function reviewRow(it, done) {
    const li = document.createElement("li");
    const flagged = !done && (it.needsReview || it.contradicts);
    const later = !done && it.deferredUntil;
    li.className = "review-item" + (done ? " done" : "") + (flagged ? " flagged" : "") + (later ? " later" : "");
    li.dataset.path = it.path;
    li.dataset.revision = done ? done.revision : it.revision;
    const badges =
      (!done && it.needsReview ? `<span class="badge warn">needs review</span>` : "") +
      (!done && it.contradicts ? `<span class="badge warn">contradicts</span>` : "") +
      (later ? `<span class="badge">back on ${esc(it.deferredUntil)}</span>` : "") +
      (done ? `<span class="badge done">${esc(done.status)}</span>` : "");
    const meta = [it.type, done ? null : it.status].filter(Boolean).map(esc);
    if (typeof it.confidence === "number") meta.push("confidence " + esc(it.confidence.toFixed(2)));
    if (it.source) meta.push("source " + esc(it.source));
    if (it.approvers) meta.push("can be decided by " + esc(it.approvers.join(", ")) + " or an admin");
    if (!done) {
      if (it.agent) {
        const person = it.author && it.author !== it.agent ? " (" + esc(it.author) + ")" : "";
        meta.push("last change by " + esc(it.agent) + person);
      } else if (it.author) {
        meta.push("last change by " + esc(it.author));
      }
      // A deferred row's wait would count from the defer commit.
      if (!later && typeof it.waitDays === "number") {
        meta.push(it.waitDays === 0 ? "waiting less than a day"
          : it.waitDays === 1 ? "waiting 1 day" : "waiting " + esc(it.waitDays) + " days");
      }
    }
    const actions = done
      ? `<button type="button" class="ghost" data-action="reopen" aria-label="Reopen ${esc(it.path)}">Reopen</button>`
      : `<button type="button" data-action="approve" aria-label="Approve ${esc(it.path)}">Approve</button>` +
        `<button type="button" class="ghost" data-action="decline" aria-label="Decline ${esc(it.path)}">Decline</button>` +
        `<button type="button" class="ghost" data-action="defer" aria-label="Later ${esc(it.path)}">Later</button>` +
        `<button type="button" class="ghost" data-review-edit aria-label="Edit ${esc(it.path)}">Edit</button>`;
    const causes = !done && Array.isArray(it.reviewCauses) ? it.reviewCauses : [];
    let toggle = "";
    if (!done) {
      const label = relatedNotes(it).length ? "Read and compare" : "Read in full";
      toggle = `<button type="button" class="ghost" data-review-toggle aria-expanded="false" ` +
        `aria-label="${label} ${esc(it.path)}">${label}</button>`;
    }
    const pick = done ? "" :
      `<label class="review-pick"><input type="checkbox" data-review-select aria-label="Select ${esc(it.path)}"></label>`;
    li.innerHTML =
      `<div class="result-head">${pick}<span class="review-title">${esc(it.title || it.path)}</span>` +
      `<span class="badges">${badges}</span></div>` +
      `<div class="path">${esc(it.path)}</div>` +
      (it.excerpt ? `<div class="excerpt">${esc(it.excerpt)}</div>` : "") +
      (meta.length ? `<div class="muted">${meta.join(" · ")}</div>` : "") +
      (causes.length ? `<div class="muted">Why it waits: ${causes.map((c) => esc(causeText(c))).join(" · ")}</div>` : "") +
      (it.contradicts ? `<div class="muted link">contradicts <span class="mono">${esc(it.contradicts)}</span></div>` : "") +
      (it.supersedes ? `<div class="muted link">supersedes <span class="mono">${esc(it.supersedes)}</span></div>` : "") +
      (done ? "" : `<input type="text" class="review-reason" data-review-reason maxlength="500" ` +
        `placeholder="Reason (optional)" aria-label="Reason for ${esc(it.path)}, optional">`) +
      `<div class="review-actions">${actions}${toggle}</div>`;
    const reason = li.querySelector("[data-review-reason]");
    if (reason) reason.value = reviewReasons.get(it.path) || "";
    const box = li.querySelector("[data-review-select]");
    if (box) {
      box.checked = reviewSelected.has(it.path);
      box.disabled = bulkRunning;
    }
    if (!done) syncReviewButtons(li);
    return li;
  }

  // Select all leaves out the rows that ask for a closer look; they can still be ticked by hand.
  function bulkEligible(it) {
    return !it.needsReview && !it.contradicts && it.canReview !== false && !it.deferredUntil;
  }

  function syncReviewBulk() {
    $("reviewBulk").hidden = !reviewItems.size;
    $("reviewSelected").textContent = `${reviewSelected.size} selected`;
    const eligible = visibleReviewItems().filter(bulkEligible);
    const ticked = eligible.filter((it) => reviewSelected.has(it.path)).length;
    const all = $("reviewSelectAll");
    all.checked = eligible.length > 0 && ticked === eligible.length;
    all.indeterminate = ticked > 0 && ticked < eligible.length;
    all.disabled = bulkRunning || !eligible.length;
    const off = !reviewSelected.size || bulkRunning || reviewBusy.size > 0;
    $("reviewApproveSelected").disabled = off;
    $("reviewDeclineSelected").disabled = off;
    $("reviewLaterSelected").disabled = off;
    laterDate.disabled = bulkRunning;
    for (const id of [...Object.values(REVIEW_FILTERS).map((f) => f.id), "reviewFilterClear"]) {
      $(id).disabled = bulkRunning || reviewBusy.size > 0;
    }
  }

  // Bring the drawn rows' checkboxes and buttons up to date without a redraw.
  function syncReviewRows() {
    reviewList.querySelectorAll(".review-item").forEach((li) => {
      const box = li.querySelector("[data-review-select]");
      if (box) {
        box.checked = reviewSelected.has(li.dataset.path);
        box.disabled = bulkRunning;
      }
      syncReviewButtons(li);
    });
  }

  // The notes a queued memory points at. A YAML list arrives as the string "[a.md, b.md]".
  function relatedNotes(it) {
    const out = [];
    for (const [kind, value] of [["supersedes", it.supersedes], ["contradicts", it.contradicts]]) {
      if (!value) continue;
      const list = value.startsWith("[") && value.endsWith("]") ? value.slice(1, -1).split(", ") : [value];
      for (const path of list) {
        if (path && path !== it.path && !out.some((o) => o.path === path)) out.push({ kind, path });
      }
    }
    return out;
  }

  function reviewRowFor(path) {
    return [...reviewList.querySelectorAll(".review-item")].find((li) => li.dataset.path === path);
  }

  // Approve and Decline on an open row need the listed revision to be the one whose text is on screen.
  // An unsaved correction also holds back a plain Approve, which would approve the uncorrected text.
  function syncReviewButtons(li) {
    const path = li.dataset.path;
    const shown = openReview !== path ||
      (reviewDetail !== null && reviewDetail.revision === li.dataset.revision);
    const busy = reviewBusy.has(path) || bulkRunning;
    li.querySelectorAll(".review-actions button[data-action]").forEach((b) => {
      const held = (b.dataset.action === "approve" || b.dataset.action === "defer") && reviewEdits.has(path);
      b.disabled = !shown || busy || held;
      b.title = held ? "Save or cancel your correction first" : "";
    });
    li.querySelectorAll("[data-review-edit]").forEach((b) => { b.disabled = busy; });
    const locked = !shown || busy;
    li.querySelectorAll(".review-edit button").forEach((b) => { b.disabled = locked; });
    li.querySelectorAll(".review-edit textarea").forEach((t) => { t.readOnly = locked; });
    const item = reviewItems.get(path) || reviewed.get(path)?.item;
    if (item?.canReview === false) {
      // Cancel stays: a correction kept from another key must still be possible to discard.
      li.querySelectorAll(".review-actions button[data-action], [data-review-edit], .review-edit button[data-edit-action='save']").forEach((b) => {
        b.disabled = true;
        b.title = "Only the folder's approvers or an admin can decide this";
      });
    }
  }

  // A textarea holds \n line endings only.
  const plainLines = (s) => s.replace(/\r\n?/g, "\n");

  // The frontmatter block (FRONTMATTER_BLOCK in MemoryReview.kt) and what follows it. Only the body is
  // edited: a typo in the YAML header would drop the note from the queue.
  function splitNote(content) {
    const m = content.match(/^\uFEFF?---\r?\n[\s\S]*?\r?\n---\r?\n?/);
    const head = m ? m[0] : "";
    return { head, body: content.slice(head.length) };
  }

  function placeReviewEditor(edit, view) {
    if (view.height !== undefined) edit.style.height = view.height;
    if (view.focused) edit.focus({ preventScroll: true });
    if (view.start !== undefined) edit.setSelectionRange(view.start, view.end);
    if (view.top !== undefined) edit.scrollTop = view.top;
  }

  // DOM calls and textContent only: note text is untrusted.
  function showReviewEditor(node, proposal) {
    const path = proposal.path;
    let box = node.querySelector(".review-edit");
    if (!box) {
      box = document.createElement("div");
      box.className = "review-edit";
      const edit = document.createElement("textarea");
      edit.className = "merge-edit";
      edit.spellcheck = false;
      edit.setAttribute("aria-label", "Corrected text for " + path);
      edit.value = reviewEdits.get(path).text ?? splitNote(proposal.content).body;
      edit.addEventListener("input", () => {
        const entry = reviewEdits.get(path);
        if (entry) entry.text = edit.value;
      });
      const actions = document.createElement("div");
      actions.className = "review-actions";
      for (const [action, label, style] of [["save", "Save and approve", ""], ["cancel", "Cancel", "ghost"]]) {
        const b = document.createElement("button");
        b.type = "button";
        b.className = style;
        b.dataset.editAction = action;
        b.setAttribute("aria-label", `${label} ${path}`);
        b.textContent = label;
        actions.append(b);
      }
      box.append(edit, actions);
      node.append(box);
    }
    if (reviewEditView && reviewEditView.path === path) {
      placeReviewEditor(box.querySelector("textarea"), reviewEditView);
      reviewEditView = null;
    }
  }

  function markOpen(li) {
    li.classList.add("open");
    const toggle = li.querySelector("[data-review-toggle]");
    toggle.setAttribute("aria-expanded", "true");
    toggle.setAttribute("aria-label", "Close " + li.dataset.path);
    toggle.textContent = "Close";
  }

  function openReviewRow(li, it) {
    openReview = it.path;
    markOpen(li);
    const node = document.createElement("div");
    node.className = "review-detail";
    li.append(node);
    loadReviewDetail(li, it);
  }

  function closeReviewRow() {
    const li = openReview && reviewRowFor(openReview);
    const it = openReview && reviewItems.get(openReview);
    // Keep a real correction for the next open; drop an editor nothing was changed in.
    const edit = openReview && reviewEdits.get(openReview);
    if (edit && (edit.text === null ||
        (reviewDetail && edit.text === plainLines(splitNote(reviewDetail.proposal.content).body)))) {
      reviewEdits.delete(openReview);
    }
    reviewEditView = null;
    openReview = null;
    reviewDetail = null;
    reviewNotice = "";
    reviewDetailSeq++;
    if (!li) return;
    li.classList.remove("open");
    li.querySelector(".review-detail")?.remove();
    const toggle = li.querySelector("[data-review-toggle]");
    if (toggle) {
      const label = it && relatedNotes(it).length ? "Read and compare" : "Read in full";
      toggle.setAttribute("aria-expanded", "false");
      toggle.setAttribute("aria-label", `${label} ${li.dataset.path}`);
      toggle.textContent = label;
    }
    syncReviewButtons(li);
  }

  async function fetchReviewNote(path) {
    try {
      const r = await api(`${base}/api/v1/file?path=${encodeURIComponent(path)}`, { cache: "no-store" });
      if (!r.ok) return { path, status: r.status };
      const f = await r.json();
      return { path, status: 200, revision: f.revision, content: f.content };
    } catch (err) {
      console.error("review note failed", err);
      return { path, status: 0 };
    }
  }

  async function fetchRelatedNotes(it) {
    return Promise.all(relatedNotes(it).map(async (n) => ({ ...(await fetchReviewNote(n.path)), kind: n.kind })));
  }

  // Changes when a related note's revision, path or availability does.
  const relatedSignature = (notes) => JSON.stringify(notes.map((n) => [n.kind, n.path, n.status, n.revision]));

  async function loadReviewDetail(li, it) {
    const seq = ++reviewDetailSeq;
    reviewDetail = null;
    const node = li.querySelector(".review-detail");
    node.textContent = "Loading…";
    node.setAttribute("aria-busy", "true");
    syncReviewButtons(li);
    const [proposal, related] = await Promise.all([fetchReviewNote(it.path), fetchRelatedNotes(it)]);
    if (seq !== reviewDetailSeq) return;
    if ([proposal, ...related].some((n) => n.status === 401)) { showLocked(); return; }
    if (proposal.status === 200 && proposal.revision !== it.revision) {
      // The row's data is older than the file: wait for the next list rather than mix the two.
      reviewMsg.textContent = `${it.path} changed since the list was loaded, reloading`;
      scheduleReview();
      return;
    }
    renderReviewDetail(node, proposal, related, reviewNotice);
    node.removeAttribute("aria-busy");
    if (proposal.status === 200) {
      reviewDetail = { path: it.path, revision: proposal.revision, node, proposal, signature: relatedSignature(related) };
    }
    syncReviewButtons(li);
  }

  // After a queue reload the proposal is unchanged, but a note it points at may not be.
  async function refreshRelatedNotes(it) {
    const detail = reviewDetail;
    const seq = ++reviewDetailSeq;
    const related = await fetchRelatedNotes(it);
    if (seq !== reviewDetailSeq || reviewDetail !== detail) return;
    if (related.some((n) => n.status === 401)) { showLocked(); return; }
    const signature = relatedSignature(related);
    if (signature === detail.signature) return;
    const view = reviewView();
    const focused = [...detail.node.querySelectorAll("pre")].indexOf(view.inside);
    detail.signature = signature;
    renderReviewDetail(detail.node, detail.proposal, related, "The related note changed; it is shown as it is now.");
    const panes = detail.node.querySelectorAll("pre");
    panes.forEach((p, i) => { p.scrollTop = view.pres[i] || 0; });
    if (focused >= 0) panes[focused]?.focus({ preventScroll: true });
    const edit = detail.node.querySelector(".review-edit textarea");
    if (edit && view.edit) placeReviewEditor(edit, view.edit);
    if (view.inside?.isConnected) view.inside.focus({ preventScroll: true });
  }

  // Which lines differ, by a line LCS between the common start and end. null when too long to compare.
  function markLines(oldText, newText) {
    const key = (line) => line.replace(/\r$/, "");
    const a = oldText.split("\n").map(key);
    const b = newText.split("\n").map(key);
    let start = 0;
    while (start < a.length && start < b.length && a[start] === b[start]) start++;
    let end = 0;
    while (end < a.length - start && end < b.length - start && a[a.length - 1 - end] === b[b.length - 1 - end]) end++;
    const n = a.length - start - end;
    const m = b.length - start - end;
    if (n * m > 1000000) return null;
    const w = m + 1;
    const lcs = new Uint32Array((n + 1) * w);
    for (let i = n - 1; i >= 0; i--) {
      for (let j = m - 1; j >= 0; j--) {
        lcs[i * w + j] = a[start + i] === b[start + j]
          ? lcs[(i + 1) * w + j + 1] + 1
          : Math.max(lcs[(i + 1) * w + j], lcs[i * w + j + 1]);
      }
    }
    const removed = new Set();
    const added = new Set();
    let i = 0;
    let j = 0;
    while (i < n || j < m) {
      if (i < n && j < m && a[start + i] === b[start + j]) { i++; j++; }
      else if (j >= m || (i < n && lcs[(i + 1) * w + j] >= lcs[i * w + j + 1])) removed.add(start + i++);
      else added.add(start + j++);
    }
    return { removed, added };
  }

  // Text nodes only: note text is untrusted.
  function renderLines(pre, text, changed, tag) {
    pre.textContent = "";
    text.split("\n").forEach((line, i) => {
      if (i) pre.append("\n");
      if (!changed.has(i)) { pre.append(line); return; }
      const mark = document.createElement(tag);
      mark.textContent = line;
      pre.append(mark);
    });
  }

  function reviewColumn(label, note) {
    const col = document.createElement("div");
    const head = document.createElement("div");
    head.className = "muted";
    head.textContent = `${label} · ${note.path}`;
    col.append(head);
    if (note.status === 200) {
      const pre = document.createElement("pre");
      pre.tabIndex = 0;
      pre.setAttribute("role", "region");
      pre.setAttribute("aria-label", `${label} note ${note.path}`);
      pre.textContent = note.content;
      col.append(pre);
      return col;
    }
    const msg = document.createElement("div");
    if (note.status === 404 && label !== "Proposed") {
      msg.textContent = "This note no longer exists at this path.";
    } else {
      msg.textContent = "Could not load this note. ";
      msg.append(retryButton(() => {
        const li = reviewRowFor(openReview);
        const it = reviewItems.get(openReview);
        if (li && it) loadReviewDetail(li, it);
      }));
    }
    col.append(msg);
    return col;
  }

  function renderReviewDetail(node, proposal, related, notice) {
    const live = node.querySelector(".review-edit"); // a redraw of the same revision keeps the textarea
    node.textContent = "";
    const say = (text) => {
      const line = document.createElement("div");
      line.className = "review-notice";
      line.textContent = text;
      node.append(line);
    };
    if (notice) say(notice);
    const grid = document.createElement("div");
    grid.className = "review-compare";
    const proposed = reviewColumn("Proposed", proposal);
    let proposalMarked = false;
    let tooLong = false;
    for (const n of related) {
      const col = reviewColumn(n.kind === "supersedes" ? "Superseded" : "Contradicted", n);
      grid.append(col);
      if (n.kind === "supersedes" && n.status === 200 && proposal.status === 200) {
        const marks = markLines(n.content, proposal.content);
        if (!marks) { tooLong = true; continue; }
        renderLines(col.querySelector("pre"), n.content, marks.removed, "del");
        // The proposal can carry one set of marks: those against the first superseded note.
        if (!proposalMarked) renderLines(proposed.querySelector("pre"), proposal.content, marks.added, "ins");
        proposalMarked = true;
      }
    }
    if (tooLong) say("Too long to mark the changed lines.");
    grid.append(proposed);
    node.append(grid);
    const entry = reviewEdits.get(proposal.path);
    if (proposal.status === 200 && entry) {
      if (entry.text !== null && entry.revision !== proposal.revision) {
        say("The memory changed since you started correcting it; your correction is kept. " +
          "Check it against the new text before saving.");
      }
      entry.revision = proposal.revision;
      if (live) node.append(live);
      showReviewEditor(node, proposal);
    }
  }

  // What a redraw of the list would lose: scroll positions and the focused control in the open row.
  function reviewView() {
    const view = { top: reviewList.scrollTop, pres: [], inside: null, button: null, pick: null, reason: null,
      mark: rowFocus(reviewList) };
    const focused = document.activeElement;
    if (focused && reviewList.contains(focused) && focused.matches("[data-review-reason]")) {
      view.reason = { path: focused.closest(".review-item").dataset.path, start: focused.selectionStart, end: focused.selectionEnd };
    }
    if (focused && reviewList.contains(focused) && focused.matches("[data-review-select]")) {
      view.pick = focused.closest(".review-item").dataset.path;
    }
    const li = reviewList.querySelector(".review-item.open");
    if (!li) return view;
    view.pres = [...li.querySelectorAll(".review-detail pre")].map((p) => p.scrollTop);
    const edit = li.querySelector(".review-edit textarea");
    if (edit) {
      view.edit = { focused: focused === edit, start: edit.selectionStart, end: edit.selectionEnd,
        top: edit.scrollTop, height: edit.style.height };
    }
    // Focus on the row itself (settleFocus puts it there) is not on a button: view.mark restores it.
    if (focused && focused !== li && li.contains(focused)) {
      if (focused.closest(".review-detail")) view.inside = focused;
      else if (!view.pick && !view.reason) {
        view.button = focused.dataset.action ? `[data-action="${focused.dataset.action}"]`
          : focused.matches("[data-review-edit]") ? "[data-review-edit]" : "[data-review-toggle]";
      }
    }
    return view;
  }

  function restoreReviewRow(view) {
    const it = openReview && reviewItems.get(openReview);
    const li = it && reviewRowFor(openReview);
    if (li) {
      if (reviewDetail && reviewDetail.revision === it.revision) {
        markOpen(li);
        li.append(reviewDetail.node);
        syncReviewButtons(li);
        li.querySelectorAll(".review-detail pre").forEach((p, i) => { p.scrollTop = view.pres[i] || 0; });
        const edit = li.querySelector(".review-edit textarea");
        if (edit && view.edit) placeReviewEditor(edit, view.edit);
        refreshRelatedNotes(it);
      } else {
        if (reviewDetail) {
          reviewNotice = "This memory changed while you were reading it; the new version is shown below.";
          reviewMsg.textContent = reviewNotice;
        }
        // The editor is drawn again once the new text has loaded.
        if (view.edit) reviewEditView = { ...view.edit, path: openReview };
        openReviewRow(li, it);
      }
      const focus = view.inside || (view.button && li.querySelector(view.button));
      if (focus && focus.isConnected) focus.focus({ preventScroll: true });
    }
    if (view.pick) reviewRowFor(view.pick)?.querySelector("[data-review-select]")?.focus({ preventScroll: true });
    const reason = view.reason && reviewRowFor(view.reason.path)?.querySelector("[data-review-reason]");
    if (reason) {
      reason.focus({ preventScroll: true });
      reason.setSelectionRange(view.reason.start, view.reason.end);
    }
    reviewList.scrollTop = view.top;
    settleFocus(reviewList, view.mark, $("reviewRefresh"));
  }

  async function postReview(path, action, revision, reason) {
    const until = action === "defer" ? { until: laterDate.value } : {};
    return api(`${base}/api/v1/memory/review`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      // Only when typed: an engine before contract 0.44.0 rejects the unknown key.
      // A defer takes no reason: one typed in the row stays there for the decision.
      body: JSON.stringify({ path, action, expectedRevision: revision, ...until,
        ...(action !== "defer" && reason && reason.trim() ? { reason: reason.trim() } : {}) }),
    });
  }

  // Approving a procedure retires only an already approved version, and the queue is newest first:
  // a ticked note that another ticked note supersedes has to go first.
  function reviewOrder(paths) {
    const picked = new Set(paths);
    const visited = new Set();
    const out = [];
    const visit = (path) => {
      if (visited.has(path)) return;
      visited.add(path);
      for (const n of relatedNotes(reviewItems.get(path))) {
        if (n.kind === "supersedes" && picked.has(n.path)) visit(n.path);
      }
      out.push(path);
    };
    paths.forEach(visit);
    return out;
  }

  async function actOnSelected(action) {
    if (bulkRunning || reviewBusy.size || !reviewSelected.size) return;
    const until = action === "defer" ? laterUntil() : "";
    if (action === "defer" && !until) return;
    const picked = new Map([...reviewSelected].filter(([path]) => reviewShown(reviewItems.get(path)))
      .map(([path, revision]) => [path, { revision, item: reviewItems.get(path) }]));
    if (!picked.size) return;
    // Like a row's own Approve: never approve the uncorrected text while a correction is unsaved.
    const held = action === "approve" ? [...picked.keys()].filter((path) => reviewEdits.has(path))
      : action === "defer" ? [...picked.keys()].filter((path) => reviewEdits.has(path)) : [];
    if (held.length) {
      reviewMsg.textContent = `Nothing was ${action === "defer" ? "set aside" : "approved"}. Save or cancel the open correction first, or untick: ` +
        held.slice(0, 5).join(", ") + (held.length > 5 ? ` and ${held.length - 5} more.` : ".");
      return;
    }
    const items = [...picked.values()].map((p) => p.item);
    const flagged = items.filter((it) => it.needsReview || it.contradicts).length;
    const replacing = action === "approve" ? items.filter((it) => it.supersedes).length : 0;
    const noun = picked.size === 1 ? "memory" : "memories";
    let question = action === "defer"
      ? `Set aside ${picked.size} ${noun} until ${until}? Each is saved as its own commit.`
      : `${action === "approve" ? "Approve" : "Decline"} ${picked.size} ${noun}? Each is saved as its own commit.`;
    if (flagged) question += ` Flagged or contradicting: ${flagged}.`;
    if (replacing) question += ` Superseding another memory: ${replacing}.`;
    // A batch sends no reasons and a decided row's draft is dropped, so say so before that happens.
    // A defer keeps both: its rows stay in the queue.
    const drafts = action === "defer" ? 0 : [...picked.keys()].filter((path) => (reviewReasons.get(path) || "").trim()).length;
    if (drafts) question += ` Typed reasons that will be discarded, not saved: ${drafts}.`;
    const corrections = [...picked.keys()].filter((path) => (reviewEdits.get(path)?.text ?? null) !== null).length;
    if (corrections) question += ` Unsaved corrections that will be discarded: ${corrections}.`;
    if (!window.confirm(question)) return;

    const order = reviewOrder([...picked.keys()]);
    bulkRunning = true;
    const run = ++bulkSeq;
    reviewSeq++; // a list reply already in flight must not redraw
    reviewTarget = null; // the reload at the end must keep the batch's summary
    reviewMsg.textContent = "";
    syncReviewRows();
    syncReviewBulk();

    const changed = [];
    const refused = [];
    const waiting = [];
    const barred = [];
    let succeeded = 0;
    let failed = 0;
    let stopped = "";
    for (const path of order) {
      // resetLists() has already reset everything for the new engine or key.
      if (run !== bulkSeq) return;
      $("reviewSelected").textContent = `${succeeded + changed.length + refused.length + failed + 1 + waiting.length + barred.length} of ${order.length}`;
      const { revision, item } = picked.get(path);
      // Approved now, it would not retire the refused version it supersedes, and both could end up active.
      // Declining retires nothing, so it never waits. Select all leaves out a version this caller cannot decide: wait for that one too.
      if (action === "approve" && relatedNotes(item).some((n) => n.kind === "supersedes" && (refused.includes(n.path) || waiting.includes(n.path) || barred.includes(n.path) ||
          reviewItems.get(n.path)?.canReview === false || (reviewItems.get(n.path)?.deferredUntil && !picked.has(n.path)) ||
          (reviewItems.has(n.path) && !reviewShown(reviewItems.get(n.path)))))) {
        waiting.push(path);
        reviewSelected.delete(path);
        continue;
      }
      try {
        const r = await postReview(path, action, revision);
        const j = r.ok ? await r.json() : null;
        if (run !== bulkSeq) return;
        if (r.status === 401) { showLocked(); return; }
        // This refusal is about one note, not the key: skip it and go on.
        const e = r.status === 403 ? await r.json().catch(() => null) : null;
        if (run !== bulkSeq) return;
        if (e && e.error === "own_agent_proposal") {
          refused.push(path);
          reviewSelected.delete(path);
          continue;
        }
        if (e && e.error === "not_approver") {
          barred.push(path);
          reviewSelected.delete(path);
          continue;
        }
        if (r.status === 403) {
          stopped = "This engine needs a writer or admin to review memories.";
          break;
        }
        if (r.ok) {
          if (action !== "defer") {
            reviewed.set(path, { item, status: j.status, revision: j.revision });
            reviewReasons.delete(path);
          }
          reviewEdits.delete(path);
          succeeded++;
        } else if (r.status === 409) {
          changed.push(path);
        } else {
          failed++;
        }
        reviewSelected.delete(path);
        // An open row's reload notice would overwrite the summary.
        if ((r.ok || r.status === 409) && openReview === path) closeReviewRow();
      } catch (err) {
        if (run !== bulkSeq) return;
        stopped = `${action} failed: ${err}`;
        break;
      }
    }

    bulkRunning = false;
    syncReviewRows();
    syncReviewBulk();
    let summary = action === "defer"
      ? `Set aside ${succeeded} of ${order.length} until ${until}.`
      : `${action === "approve" ? "Approved" : "Declined"} ${succeeded} of ${order.length}.`;
    if (changed.length) {
      summary += ` ${changed.length} changed or ${changed.length === 1 ? "was" : "were"} superseded since you loaded ` +
        `${changed.length === 1 ? "it" : "them"}: ${changed.slice(0, 5).join(", ")}` +
        (changed.length > 5 ? ` and ${changed.length - 5} more.` : ".");
    }
    if (refused.length) {
      summary += ` ${refused.length} not approved because your own agent wrote or changed ` +
        `${refused.length === 1 ? "it" : "them"}, so another person must approve: ${refused.slice(0, 5).join(", ")}` +
        (refused.length > 5 ? ` and ${refused.length - 5} more.` : ".");
    }
    if (waiting.length) {
      summary += ` ${waiting.length} left waiting because the memory superseded by ` +
        `${waiting.length === 1 ? "it" : "each"} has to be approved first: ${waiting.slice(0, 5).join(", ")}` +
        (waiting.length > 5 ? ` and ${waiting.length - 5} more.` : ".");
    }
    if (barred.length) {
      summary += ` ${barred.length} skipped because only a folder's approvers or an admin can decide ` +
        `${barred.length === 1 ? "it or the memory it replaces" : "them or the memories they replace"}: ` +
        barred.slice(0, 5).join(", ") + (barred.length > 5 ? ` and ${barred.length - 5} more.` : ".");
    }
    if (failed) summary += ` ${failed} failed.`;
    const rest = order.length - succeeded - changed.length - refused.length - waiting.length - barred.length - failed;
    if (rest) summary += ` ${rest} not ${action === "defer" ? "set aside" : "decided"}. ${stopped}`;
    reviewMsg.textContent = summary;
    await loadReview();
    if (run === bulkSeq) sayHidden(order);
    if (document.activeElement === document.body) $("reviewRefresh").focus();
  }

  async function act(path, action, revision, item, reason) {
    const until = action === "defer" ? laterUntil() : "";
    if (action === "defer" && !until) return;
    const row = reviewRowFor(path);
    const buttons = row ? row.querySelectorAll(".review-actions button") : [];
    const mark = rowFocus(reviewList);
    buttons.forEach((b) => { b.disabled = true; });
    reviewBusy.add(path);
    if (row) syncReviewButtons(row); // locks an open editor: text typed now would be lost
    syncReviewBulk();
    reviewMsg.textContent = `${action} ${path}…`;
    let ok = false;
    const engine = base, vault = vaultId;
    try {
      const r = await postReview(path, action, revision, reason);
      // The engine or vault was switched mid-request: this answer belongs to the previous one.
      if (base !== engine || vaultId !== vault) return;
      // Decided or changed: untick it here, so the reload keeps this action's message.
      if (r.ok || r.status === 409) reviewSelected.delete(path);
      if (r.ok) {
        if (action !== "defer") reviewReasons.delete(path);
        const j = await r.json();
        if (base !== engine || vaultId !== vault) return;
        if (openReview === path) closeReviewRow();
        if (action === "reopen") reviewed.delete(path);
        else if (action !== "defer") reviewed.set(path, { item: item || { path, title: path }, status: j.status, revision: j.revision });
        reviewMsg.textContent = action === "defer" ? `${path} set aside, back on ${until}` : `${path} → ${j.status}`;
        reviewEdits.delete(path);
        ok = true;
      } else if (r.status === 409) {
        let j = null;
        try { j = await r.json(); } catch (_) {}
        if (base !== engine || vaultId !== vault) return;
        reviewed.delete(path);
        reviewMsg.textContent = j && (j.error === "superseded" || j.error === "not_waiting") && j.message
          ? j.message
          : `${path} changed since you loaded it, reloaded`;
      } else if (r.status === 401 || r.status === 403) {
        let j = null;
        if (r.status === 403) { try { j = await r.json(); } catch (_) {} }
        if (base !== engine || vaultId !== vault) return;
        reviewMsg.textContent = j && (j.error === "own_agent_proposal" || j.error === "not_approver") && j.message
          ? j.message
          : "This engine needs a writer or admin to review memories.";
      } else {
        const msg = await errorText(r, `${action} failed`);
        if (base !== engine || vaultId !== vault) return;
        reviewMsg.textContent = msg;
      }
    } catch (err) {
      if (base !== engine || vaultId !== vault) return;
      reviewMsg.textContent = `${action} failed: ${err}`;
    }
    reviewBusy.delete(path);
    syncReviewBulk();
    const reading = openReview === path; // the reload itself says when it closes an open row
    await loadReview();
    if (base !== engine || vaultId !== vault) return;
    if (!reading) sayHidden([path]);
    // A failed list reload redraws nothing: unlock the editor here.
    const drawn = reviewRowFor(path);
    if (drawn) syncReviewButtons(drawn);
    settleFocus(reviewList, mark, $("reviewRefresh"));
    return ok;
  }

  // Save the corrected body over the shown revision, then approve exactly the revision the save
  // returned: a write in between makes the approval a 409.
  async function saveAndApprove(path) {
    const entry = reviewEdits.get(path);
    const item = reviewItems.get(path);
    // A refused approval must not leave a saved correction behind.
    if (!entry || !item || item.canReview === false || bulkRunning || reviewBusy.has(path)) return;
    if (openReview !== path || !reviewDetail || reviewDetail.revision !== item.revision) return;
    const { revision, content } = reviewDetail.proposal;
    const { head, body } = splitNote(content);
    const text = entry.text ?? plainLines(body);
    if (!text.trim()) {
      reviewMsg.textContent = "A memory cannot be saved blank. Decline it instead.";
      return;
    }
    if (text === plainLines(body)) {
      await act(path, "approve", revision, item, reviewReasons.get(path));
      return;
    }
    const next = body.includes("\r\n") ? text.replace(/\n/g, "\r\n") : text;
    const sync = () => {
      syncReviewBulk();
      const row = reviewRowFor(path);
      if (row) syncReviewButtons(row);
    };
    const engine = base, vault = vaultId;
    const mark = rowFocus(reviewList); // closing the editor removes the pressed button before act() looks
    reviewBusy.add(path);
    sync();
    reviewMsg.textContent = `saving ${path}…`;
    let saved = null;
    let failure = "";
    try {
      const r = await api(`${base}/api/v1/file?path=${encodeURIComponent(path)}`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ content: head + next, expectedRevision: revision }),
      });
      if (r.ok) {
        saved = (await r.json()).revision;
      } else if (r.status === 409) {
        failure = `${path} changed since you loaded it; your correction is kept and the list is reloading`;
      } else if (r.status === 401 || r.status === 403) {
        failure = "This engine needs a writer or admin to review memories.";
      } else {
        failure = await errorText(r, "save failed");
      }
    } catch (err) {
      failure = `save failed: ${err}`;
    }
    // The engine or vault was switched mid-request: never approve on the new one.
    if (base !== engine || vaultId !== vault) return;
    reviewBusy.delete(path);
    if (saved === null) {
      await loadReview();
      if (base !== engine || vaultId !== vault) return;
      sync();
      settleFocus(reviewList, mark, $("reviewRefresh"));
      reviewMsg.textContent = failure;
      sayHidden([path]);
      return;
    }
    reviewEdits.delete(path);
    // The ticked revision is gone; untick it here, so the reload keeps the approval's message.
    reviewSelected.delete(path);
    // Closed first, so the reload does not report the reviewer's own save as a change under them.
    if (openReview === path) closeReviewRow();
    const approved = await act(path, "approve", saved, item, reviewReasons.get(path));
    if (base !== engine || vaultId !== vault) return;
    settleFocus(reviewList, mark, $("reviewRefresh"));
    if (!approved) {
      reviewMsg.textContent = "Your correction is saved but not approved: " + reviewMsg.textContent;
    }
  }

  reviewList.addEventListener("click", (ev) => {
    // A late reload must not move someone working on another row. "Enter API key" is in this list too: it keeps the target.
    if (ev.target.closest(".review-item")) reviewTarget = null;
    const editBtn = ev.target.closest("button[data-review-edit]");
    if (editBtn) {
      const row = editBtn.closest(".review-item");
      const path = row.dataset.path;
      const it = reviewItems.get(path);
      if (!it) return;
      if (openReview !== path) closeReviewRow();
      if (!reviewEdits.has(path)) reviewEdits.set(path, { revision: it.revision, text: null });
      reviewEditView = { path, focused: true };
      if (openReview !== path) openReviewRow(row, it);
      else if (reviewDetail) showReviewEditor(reviewDetail.node, reviewDetail.proposal);
      syncReviewButtons(row);
      return;
    }
    const editAction = ev.target.closest("button[data-edit-action]");
    if (editAction) {
      const row = editAction.closest(".review-item");
      const path = row.dataset.path;
      if (editAction.dataset.editAction === "save") {
        saveAndApprove(path);
        return;
      }
      reviewEdits.delete(path);
      row.querySelector(".review-edit").remove();
      syncReviewButtons(row);
      const edit = row.querySelector("[data-review-edit]");
      (edit.disabled ? row.querySelector("[data-review-toggle]") : edit).focus();
      return;
    }

    const toggle = ev.target.closest("button[data-review-toggle]");
    if (toggle) {
      const row = toggle.closest(".review-item");
      const open = openReview !== row.dataset.path;
      closeReviewRow();
      const it = reviewItems.get(row.dataset.path);
      if (open && it) openReviewRow(row, it);
      return;
    }
    const btn = ev.target.closest("button[data-action]");
    if (!btn || bulkRunning) return;
    const li = btn.closest(".review-item");
    const path = li.dataset.path;
    const done = reviewed.get(path);
    // Keep the listed item so an acted-on row can still be drawn after it leaves the queue.
    const item = done ? done.item : reviewItems.get(path);
    const revision = openReview === path && reviewDetail ? reviewDetail.revision : li.dataset.revision;
    act(path, btn.dataset.action, revision, item, done ? "" : reviewReasons.get(path));
  });

  reviewList.addEventListener("input", (ev) => {
    const input = ev.target.closest("input[data-review-reason]");
    if (input) reviewReasons.set(input.closest(".review-item").dataset.path, input.value);
  });

  reviewList.addEventListener("change", (ev) => {
    const box = ev.target.closest("input[data-review-select]");
    if (!box) return;
    const li = box.closest(".review-item");
    if (box.checked) reviewSelected.set(li.dataset.path, li.dataset.revision);
    else reviewSelected.delete(li.dataset.path);
    syncReviewBulk();
  });
  $("reviewSelectAll").addEventListener("change", (ev) => {
    if (ev.target.checked) {
      for (const it of visibleReviewItems()) if (bulkEligible(it)) reviewSelected.set(it.path, it.revision);
    } else {
      reviewSelected.clear();
    }
    syncReviewRows();
    syncReviewBulk();
  });
  $("reviewApproveSelected").addEventListener("click", () => actOnSelected("approve"));
  $("reviewDeclineSelected").addEventListener("click", () => actOnSelected("decline"));
  $("reviewLaterSelected").addEventListener("click", () => actOnSelected("defer"));

  // ── rules ─────────────────────────────────────────────────────────────
  // GET /api/v1/memory/rulebook lists the active rules, one line each; a row opens its note, and its
  // Retire button opens the note with the retire form.
  const rulesList = $("rulesList");
  const rulesMsg = $("rulesMsg");
  const RULE_GROUPS = [["policy", "Policies"], ["preference", "Preferences"], ["procedure", "Procedures"]];

  let rulesSeq = 0;
  let rulesTimer = null;
  let rulesShown = null; // the items and total on screen, as JSON

  function scheduleRules() {
    clearTimeout(rulesTimer);
    rulesTimer = setTimeout(loadRules, 500);
  }

  async function loadRules() {
    clearTimeout(rulesTimer);
    const seq = ++rulesSeq;
    const fail = (msg) => {
      if (seq !== rulesSeq) return;
      rulesMsg.textContent = msg;
      // Rows already drawn stay; otherwise the pane must not look empty or still loading.
      if (rulesList.querySelector(".rule-item")) return;
      rulesShown = null;
      $("rulesCount").textContent = "";
      rulesList.removeAttribute("aria-busy");
      setPlaceholder(rulesList, "The rules could not be loaded. ").append(retryButton(() => loadRules()));
    };
    try {
      const r = await api(`${base}/api/v1/memory/rulebook?types=policy,preference,procedure&limit=200`, { cache: "no-store" });
      if (r.status === 401) {
        if (seq === rulesSeq) showLocked();
        return;
      }
      if (!r.ok) {
        fail(await errorText(r, "rule list failed"));
        return;
      }
      const j = await r.json();
      if (seq === rulesSeq) renderRules(j);
    } catch (err) {
      fail("rule list failed: " + err);
    }
  }

  function renderRules(j) {
    const items = j.items || [];
    const total = typeof j.total === "number" ? j.total : items.length;
    const cut = total > items.length;
    $("rulesCount").textContent = cut ? `${items.length} of ${total}` : `${total} active`;
    // The engine sorts by type, then title, before it applies the limit.
    rulesMsg.textContent = cut ? "The list is cut in type order, so procedures are left out first." : "";
    rulesList.removeAttribute("aria-busy");
    // Most events change no rule: leave the rows, scroll and focus alone.
    const shown = JSON.stringify([items, total]);
    if (shown === rulesShown) return;
    rulesShown = shown;

    const scroll = rulesList.scrollTop;
    const activePath = rulesList.querySelector(".rule-item.active")?.dataset.path;
    const focused = rulesList.contains(document.activeElement) ? document.activeElement : null;
    const focusedPath = focused?.closest(".rule-item")?.dataset.path;
    const onRetire = focused?.matches("[data-rule-retire]");
    const back = backFor.noteHeading.row;
    const backPath = back && rulesList.contains(back) ? back.dataset.path : undefined;

    if (!items.length) {
      setPlaceholder(rulesList, "No active policies, preferences or procedures.");
      return;
    }
    rulesList.replaceChildren(...RULE_GROUPS.flatMap(([type, label]) => {
      const rules = items.filter((rule) => rule.type === type);
      return rules.length ? [ruleGroup(label, rules)] : [];
    }));
    const rows = [...rulesList.querySelectorAll(".rule-item")];
    const rowFor = (path) => rows.find((li) => li.dataset.path === path);
    rowFor(activePath)?.classList.add("active");
    rulesList.scrollTop = scroll;
    const focusRow = rowFor(focusedPath);
    (onRetire ? focusRow?.querySelector("[data-rule-retire]") : focusRow)?.focus({ preventScroll: true });
    if (backPath !== undefined) backFor.noteHeading.row = rowFor(backPath) || back;
  }

  function ruleGroup(label, rules) {
    const group = document.createElement("li");
    group.className = "rules-group";
    const heading = document.createElement("h3");
    heading.textContent = label;
    const list = document.createElement("ol");
    for (const rule of rules) {
      const li = document.createElement("li");
      li.className = "rule-item";
      li.dataset.path = rule.path;
      li.innerHTML =
        `<div class="rule-title">${esc(rule.title)}</div>` +
        (rule.subject ? `<div class="muted">${esc(rule.subject)}</div>` : "") +
        (rule.summary ? `<div class="rule-summary">${esc(rule.summary)}</div>` : "") +
        `<div class="path">${esc(rule.path)}</div>` +
        `<div class="review-actions"><button type="button" class="ghost" data-rule-retire aria-label="Retire ${esc(rule.path)}">Retire</button></div>`;
      const open = () => {
        document.querySelectorAll(".result.active, .rule-item.active, .browse-file.active").forEach((x) => x.classList.remove("active"));
        li.classList.add("active");
        return openNote(rule.path, li);
      };
      activatable(li, (ev) => { if (!ev.target.closest("[data-rule-retire]")) open(); });
      li.querySelector("[data-rule-retire]").addEventListener("click", () => open().then(() => showRetire(rule.path)));
      list.append(li);
    }
    group.append(heading, list);
    return group;
  }

  // ── sync conflicts ────────────────────────────────────────────────────
  // GET /api/v1/conflicts lists what sync could not merge, with base/ours/theirs for a 3-way view.
  // A row is settled with POST /api/v1/conflicts/resolve: keepMine, acceptIncoming or an edited merge.
  const conflictList = $("conflictList");
  const conflictMsg = $("conflictMsg");
  const conflictItems = new Map(); // path → entry, from the last list
  // path → { ts, text }: unsaved merge text, kept across reloads while the conflict is unchanged
  // (the store gives a re-raised conflict, with a new incoming or local version, a new ts).
  const conflictDrafts = new Map();
  const conflictBusy = new Set(); // paths with a resolve request in flight
  let openConflict = null; // path of the expanded row

  let conflictSeq = 0;
  let conflictTimer = null;

  function scheduleConflicts() {
    clearTimeout(conflictTimer);
    conflictTimer = setTimeout(loadConflicts, 500);
  }

  async function loadConflicts() {
    clearTimeout(conflictTimer);
    const seq = ++conflictSeq;
    try {
      const r = await api(`${base}/api/v1/conflicts`, { cache: "no-store" });
      if (r.status === 401) {
        if (seq === conflictSeq) showLocked();
        return;
      }
      if (!r.ok) {
        const msg = await errorText(r, "conflict list failed");
        if (seq === conflictSeq) { conflictMsg.textContent = msg; $("conflictCount").textContent = ""; }
        return;
      }
      const j = await r.json();
      if (seq === conflictSeq) renderConflicts(j);
    } catch (err) {
      if (seq === conflictSeq) conflictMsg.textContent = "conflict list failed: " + err;
    }
  }

  function renderConflicts(j) {
    const items = j.conflicts || [];
    conflictItems.clear();
    for (const c of items) conflictItems.set(c.path, c);
    if (openConflict && !conflictItems.has(openConflict)) openConflict = null;
    for (const [p, d] of [...conflictDrafts]) {
      const c = conflictItems.get(p);
      if (!c) { conflictDrafts.delete(p); continue; }
      if (c.ts !== d.ts) {
        // Saving a merge built against the old versions would also answer the new incoming one.
        conflictDrafts.delete(p);
        conflictMsg.textContent = `${p} changed since you started merging it; the unsaved merge was discarded`;
      }
    }

    // Sync reloads this list after every cycle: keep the caret and scroll of a merge being typed.
    const prevEdit = conflictList.querySelector(".conflict-item.open .merge-edit");
    const caret = prevEdit && document.activeElement === prevEdit
      ? { path: openConflict, start: prevEdit.selectionStart, end: prevEdit.selectionEnd, top: prevEdit.scrollTop, height: prevEdit.style.height }
      : null;
    const listTop = conflictList.scrollTop;

    $("conflictCount").textContent = items.length ? `${items.length} open` : "";
    conflictList.removeAttribute("aria-busy");
    const mark = rowFocus(conflictList);
    conflictList.innerHTML = "";
    if (!items.length) {
      const li = document.createElement("li");
      li.className = "empty";
      li.textContent = "No open sync conflicts.";
      conflictList.append(li);
      settleFocus(conflictList, mark, $("conflictRefresh"));
      return;
    }
    for (const c of items) conflictList.append(conflictRow(c));
    conflictList.scrollTop = listTop;
    const edit = caret && caret.path === openConflict && conflictList.querySelector(".conflict-item.open .merge-edit");
    if (edit) {
      edit.style.height = caret.height;
      edit.focus({ preventScroll: true });
      edit.setSelectionRange(caret.start, caret.end);
      edit.scrollTop = caret.top;
    }
    settleFocus(conflictList, mark, $("conflictRefresh"));
  }

  // Binary files cannot take the incoming version as is (the server answers 422 unsupported).
  const canTakeTheirs = (c) => c.path.endsWith(".md") || c.quarantined;
  // Sync decodes every side as UTF-8, so a binary file shows replacement characters or NULs.
  const looksBinary = (c) =>
    !c.path.endsWith(".md") && [c.base, c.ours, c.theirs].some((t) => t != null && (t.includes("\u{FFFD}") || t.includes("\0")));

  function conflictRow(c) {
    const li = document.createElement("li");
    li.className = "conflict-item" + (c.quarantined ? " quarantined" : "");
    li.dataset.path = c.path;
    const badges =
      (c.reasons || []).map((r) => `<span class="badge">${esc(r)}</span>`).join("") +
      (c.quarantined ? `<span class="badge bad">quarantined (secrets)</span>` : "");
    const when = c.ts ? new Date(c.ts).toLocaleString() : "";
    li.innerHTML =
      `<div class="result-head"><span class="path">${esc(c.path)}</span>` +
      `<span class="badges">${badges}</span></div>` +
      (when ? `<div class="muted">recorded ${esc(when)}</div>` : "");
    activatable(li, (ev) => {
      if (ev.target.closest(".conflict-detail")) return; // clicks in the merge view don't collapse it
      const open = openConflict !== c.path;
      conflictList.querySelectorAll(".conflict-item.open").forEach((x) => closeConflict(x));
      if (open) openConflictRow(li, c);
    });
    li.setAttribute("aria-expanded", "false");
    if (openConflict === c.path) openConflictRow(li, c);
    return li;
  }

  function closeConflict(li) {
    li.classList.remove("open");
    li.setAttribute("aria-expanded", "false");
    li.querySelector(".conflict-detail")?.remove();
    if (openConflict === li.dataset.path) openConflict = null;
  }

  function openConflictRow(li, c) {
    openConflict = c.path;
    li.classList.add("open");
    li.setAttribute("aria-expanded", "true");
    const detail = document.createElement("div");
    detail.className = "conflict-detail";

    const grid = document.createElement("div");
    grid.className = "merge3";
    const pres = {};
    for (const [label, side, text] of [["base", "Base", c.base], ["ours (this machine)", "Ours", c.ours], ["theirs (incoming)", "Theirs", c.theirs]]) {
      const col = document.createElement("div");
      const h = document.createElement("div");
      h.className = "muted";
      h.textContent = label;
      const pre = document.createElement("pre");
      // Focusable and named so keyboard users can scroll it; setAttribute keeps the path as plain text.
      pre.tabIndex = 0;
      pre.dataset.mergeSide = side;
      pre.setAttribute("role", "region");
      pre.setAttribute("aria-label", `${side} for ${c.path}`);
      // textContent only: a conflict's text is untrusted note content.
      if (text == null) { pre.textContent = "(absent on this side)"; pre.classList.add("absent"); }
      else pre.textContent = text;
      col.append(h, pre);
      grid.append(col);
      pres[side] = pre;
    }
    const tooLong = markMerge(c, pres);

    const edit = document.createElement("textarea");
    edit.className = "merge-edit";
    edit.spellcheck = false;
    edit.setAttribute("aria-label", "Merged content for " + c.path);
    edit.value = c.ours ?? c.theirs ?? "";
    const initial = edit.value; // read back: a textarea normalises line endings
    if (conflictDrafts.has(c.path)) edit.value = conflictDrafts.get(c.path).text;
    edit.addEventListener("input", () => {
      if (edit.value === initial) conflictDrafts.delete(c.path);
      else conflictDrafts.set(c.path, { ts: c.ts, text: edit.value });
    });

    const actions = document.createElement("div");
    actions.className = "conflict-actions";
    actions.innerHTML =
      `<button type="button" class="ghost" data-conflict-action="keepMine" aria-label="Keep ours for ${esc(c.path)}">Keep ours</button>` +
      `<button type="button" class="ghost" data-conflict-action="acceptIncoming" aria-label="Take theirs for ${esc(c.path)}">Take theirs</button>` +
      `<button type="button" data-conflict-action="content" aria-label="Save merge for ${esc(c.path)}">Save merge</button>`;
    const take = actions.querySelector('[data-conflict-action="acceptIncoming"]');
    if (!canTakeTheirs(c)) {
      take.disabled = true;
      take.title = "Only a text note can take the incoming version as is; save a merge instead.";
    }
    if (looksBinary(c)) {
      // The listed text is a lossy UTF-8 decode: saving it back would corrupt the file.
      edit.readOnly = true;
      const save = actions.querySelector('[data-conflict-action="content"]');
      save.disabled = true;
      save.title = "A binary file cannot be merged as text; keep ours, or write the file you want.";
    }
    if (conflictBusy.has(c.path)) actions.querySelectorAll("button").forEach((b) => { b.disabled = true; });

    detail.append(grid, edit, actions);
    if (tooLong.length) {
      const notice = document.createElement("div");
      notice.className = "review-notice";
      notice.textContent = `Too long to mark the changed lines: ${tooLong.join(", ")}`;
      edit.before(notice);
    }
    li.append(detail);
  }

  // Marks what each side changed from base. Returns the names of the sides too long to compare.
  function markMerge(c, pres) {
    const tooLong = [];
    if (c.base == null || looksBinary(c)) return tooLong;
    const removed = {};
    for (const [side, text] of [["Ours", c.ours], ["Theirs", c.theirs]]) {
      if (text == null) continue;
      const marks = markLines(c.base, text);
      if (!marks) { tooLong.push(side.toLowerCase()); continue; }
      renderLines(pres[side], text, marks.added, "ins");
      removed[side] = marks.removed;
    }
    if (!Object.keys(removed).length) return tooLong;
    const union = new Set(Object.values(removed).flatMap((lines) => [...lines]));
    renderLines(pres.Base, c.base, union, "del");
    const order = [...union].sort((x, y) => x - y); // renderLines emits the marks in line order
    pres.Base.querySelectorAll("del").forEach((mark, i) => {
      const ours = removed.Ours?.has(order[i]);
      const theirs = removed.Theirs?.has(order[i]);
      mark.dataset.by = ours && theirs ? "both" : ours ? "ours" : "theirs";
    });
    return tooLong;
  }

  async function resolveConflict(path, resolution, content, ack, mark = rowFocus(conflictList)) {
    const row = [...conflictList.querySelectorAll(".conflict-item")].find((li) => li.dataset.path === path);
    (row ? row.querySelectorAll("button") : []).forEach((b) => { b.disabled = true; });
    conflictBusy.add(path); // a reload mid-request redraws the row: keep its buttons disabled
    conflictMsg.textContent = `${resolution} ${path}…`;
    const body = { path, resolution };
    if (resolution === "content") body.content = content;
    if (ack) body.acknowledgeSecrets = true;
    const engine = base, vault = vaultId;
    try {
      const r = await api(`${base}/api/v1/conflicts/resolve`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body),
      });
      // The engine or vault was switched mid-request: never retry or report on the new one.
      if (base !== engine || vaultId !== vault) return;
      if (r.ok) {
        const j = await r.json();
        if (base !== engine || vaultId !== vault) return;
        conflictDrafts.delete(path);
        if (openConflict === path) openConflict = null;
        conflictMsg.textContent = `${path} resolved (${resolution}) · ${j.remainingConflicts} left`;
      } else if (r.status === 422) {
        let j = null;
        try { j = await r.json(); } catch (_) {}
        if (base !== engine || vaultId !== vault) return;
        const msg = (j && j.message) || `${resolution} failed (422)`;
        conflictMsg.textContent = msg;
        if (j && j.error === "secrets_detected" && !ack &&
            window.confirm(msg + "\n\nTake the incoming version anyway? The override is recorded in the audit log.")) {
          return resolveConflict(path, resolution, content, true, mark);
        }
      } else if (r.status === 409) {
        conflictMsg.textContent = `${path} changed since you loaded it, reloaded`;
      } else if (r.status === 404) {
        conflictDrafts.delete(path);
        conflictMsg.textContent = `${path} is already resolved, reloaded`;
      } else if (r.status === 401 || r.status === 403) {
        conflictMsg.textContent = "This engine needs a writer or admin to resolve conflicts.";
      } else {
        const msg = await errorText(r, `${resolution} failed`);
        if (base !== engine || vaultId !== vault) return;
        conflictMsg.textContent = msg;
      }
    } catch (err) {
      if (base !== engine || vaultId !== vault) return;
      conflictMsg.textContent = `${resolution} failed: ${err}`;
    }
    conflictBusy.delete(path);
    await loadConflicts();
    if (base === engine && vaultId === vault) settleFocus(conflictList, mark, $("conflictRefresh"));
  }

  conflictList.addEventListener("click", (ev) => {
    const btn = ev.target.closest("button[data-conflict-action]");
    if (!btn) return;
    const li = btn.closest(".conflict-item");
    const path = li.dataset.path;
    const resolution = btn.dataset.conflictAction;
    const edit = li.querySelector(".merge-edit");
    if (resolution !== "content" && conflictDrafts.has(path) &&
        !window.confirm(`${btn.textContent} for ${path}?\n\nThe merge you typed will be discarded.`)) {
      return;
    }
    resolveConflict(path, resolution, resolution === "content" && edit ? edit.value : null, false);
  });

  // ── trash ─────────────────────────────────────────────────────────────
  // GET /api/v1/trash lists soft-deleted notes as a tree (every path keeps its .trash/ prefix); a row is
  // put back with POST /api/v1/file/restore. The viewer never purges: nothing deleted here is lost.
  const trashList = $("trashList");
  const trashMsg = $("trashMsg");

  const trashBusy = new Set(); // trash paths with a restore request in flight

  let trashSeq = 0;
  let trashTimer = null;

  // An API delete/restore/purge sends commit.created with `tool`; an MCP delete puts `tool: "delete"` on
  // agent.activity only (its commit.created has no tool), but both carry the new .trash/ path.
  const TRASH_TOOLS = new Set(["delete", "restore", "purge"]);
  function touchesTrash(ev) {
    const d = ev.data || {};
    return TRASH_TOOLS.has(d.tool) || String(d.path || "").startsWith(".trash/");
  }

  function scheduleTrash() {
    clearTimeout(trashTimer);
    trashTimer = setTimeout(loadTrash, 500);
  }

  async function loadTrash() {
    clearTimeout(trashTimer);
    const seq = ++trashSeq;
    try {
      const r = await api(`${base}/api/v1/trash`, { cache: "no-store" });
      if (r.status === 401) {
        if (seq === trashSeq) showLocked();
        return;
      }
      if (!r.ok) {
        const msg = await errorText(r, "trash list failed");
        if (seq === trashSeq) { trashMsg.textContent = msg; $("trashCount").textContent = ""; }
        return;
      }
      const j = await r.json();
      if (seq === trashSeq) renderTrash(j);
    } catch (err) {
      if (seq === trashSeq) trashMsg.textContent = "trash list failed: " + err;
    }
  }

  function trashFiles(node, out = []) {
    if (!node) return out;
    if (node.type === "file") out.push(node);
    for (const c of node.children || []) trashFiles(c, out);
    return out;
  }

  function renderTrash(j) {
    // Newest delete first; entries whose delete date history does not record go last, by path.
    const items = trashFiles(j).sort((a, b) => {
      if (a.deletedAt && b.deletedAt) return Date.parse(b.deletedAt) - Date.parse(a.deletedAt);
      if (a.deletedAt) return -1;
      if (b.deletedAt) return 1;
      return a.path < b.path ? -1 : a.path > b.path ? 1 : 0;
    });
    $("trashCount").textContent = `${items.length} in trash`;
    trashList.removeAttribute("aria-busy");
    const mark = rowFocus(trashList);
    const listTop = trashList.scrollTop;
    trashList.innerHTML = "";
    if (!items.length) {
      const li = document.createElement("li");
      li.className = "empty";
      li.textContent = "Trash is empty. Deleted notes land here and can be restored.";
      trashList.append(li);
      settleFocus(trashList, mark, $("trashRefresh"));
      return;
    }
    for (const t of items) {
      const li = document.createElement("li");
      li.className = "trash-item";
      li.dataset.path = t.path;
      li.dataset.to = t.originalPath || "";
      li.innerHTML =
        `<div class="result-head"><span class="path">${esc(t.originalPath || t.path)}</span></div>` +
        `<div class="muted mono">${esc(t.path)}</div>` +
        // The trash spans days, so show the date as well as the time.
        (t.deletedAt ? `<div class="muted">${esc("deleted " + new Date(t.deletedAt).toLocaleString())}</div>` : "") +
        `<div class="trash-actions"><button type="button" data-trash-action="restore" aria-label="Restore ${esc(t.originalPath || t.path)}">Restore</button></div>`;
      // A reload mid-restore (another delete's event) redraws the row: keep its button disabled.
      if (trashBusy.has(t.path)) li.querySelectorAll("button").forEach((b) => { b.disabled = true; });
      trashList.append(li);
    }
    trashList.scrollTop = listTop;
    settleFocus(trashList, mark, $("trashRefresh"));
  }

  async function restoreTrash(trashPath, to) {
    const row = [...trashList.querySelectorAll(".trash-item")].find((li) => li.dataset.path === trashPath);
    const mark = rowFocus(trashList);
    (row ? row.querySelectorAll("button") : []).forEach((b) => { b.disabled = true; });
    trashBusy.add(trashPath);
    trashMsg.textContent = `restoring ${to || trashPath}…`;
    const engine = base, vault = vaultId;
    try {
      // Send `to`: a delete whose trash name was taken got a unique one, so the default could differ.
      const r = await api(`${engine}/api/v1/file/restore`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(to ? { trashPath, to } : { trashPath }),
      });
      // The engine or vault was switched mid-request: this answer belongs to the previous one's pane.
      if (base !== engine || vaultId !== vault) return;
      trashBusy.delete(trashPath);
      if (r.ok) {
        const j = await r.json();
        if (base !== engine || vaultId !== vault) return;
        trashMsg.textContent = `${j.path} restored`;
      } else if (r.status === 409) {
        trashMsg.textContent = `a note already exists at ${to || trashPath.replace(/^\.trash\//, "")}; move or rename it first, then restore`;
      } else if (r.status === 404) {
        trashMsg.textContent = `${trashPath} was already restored or removed`;
      } else if (r.status === 401 || r.status === 403) {
        trashMsg.textContent = "This engine needs a writer or admin to restore notes.";
      } else {
        const msg = await errorText(r, "restore failed");
        if (base !== engine || vaultId !== vault) return;
        trashMsg.textContent = msg;
      }
    } catch (err) {
      if (base !== engine || vaultId !== vault) return;
      trashBusy.delete(trashPath);
      trashMsg.textContent = "restore failed: " + err;
    }
    await loadTrash();
    if (base === engine && vaultId === vault) settleFocus(trashList, mark, $("trashRefresh"));
  }

  trashList.addEventListener("click", (ev) => {
    const btn = ev.target.closest("button[data-trash-action]");
    if (!btn) return;
    const li = btn.closest(".trash-item");
    restoreTrash(li.dataset.path, li.dataset.to);
  });

  // ── browse ────────────────────────────────────────────────────────────
  // GET /api/v1/tree lists the vault's files: drawn as a folder tree with note counts and memory
  // types; a note row only opens its note. Paths and types are untrusted text: textContent only.
  const browseList = $("browseList");
  const browseMsg = $("browseMsg");
  const BROWSE_PAGE = 200;
  const browseOpen = new Map(); // folder path ("" is the vault root) → entries shown

  let browseSeq = 0;
  let browseTimer = null;
  let browseShown = null; // the tree on screen, as JSON

  function scheduleBrowse() {
    clearTimeout(browseTimer);
    browseTimer = setTimeout(loadBrowse, 500);
  }

  async function loadBrowse() {
    clearTimeout(browseTimer);
    const seq = ++browseSeq;
    const fail = (msg) => {
      if (seq !== browseSeq) return;
      browseMsg.textContent = msg;
      // Rows already drawn stay; otherwise the pane must not look empty or still loading.
      if (browseList.querySelector("li:not(.empty)")) return;
      browseShown = null;
      $("browseCount").textContent = "";
      $("browseTypes").hidden = true;
      browseList.removeAttribute("aria-busy");
      // A Retry that fails again is replaced by a new one, which takes over its focus.
      const held = browseList.contains(document.activeElement);
      const retry = retryButton(() => loadBrowse());
      setPlaceholder(browseList, "The notes could not be listed. ").append(retry);
      if (held) retry.focus({ preventScroll: true });
    };
    try {
      const r = await api(`${base}/api/v1/tree`, { cache: "no-store" });
      if (r.status === 401) {
        if (seq === browseSeq) showLocked();
        return;
      }
      if (!r.ok) {
        fail(await errorText(r, "note list failed"));
        return;
      }
      const tree = await r.json();
      if (seq === browseSeq) renderBrowse(tree);
    } catch (err) {
      fail("note list failed: " + err);
    }
  }

  function renderBrowse(tree) {
    browseList.removeAttribute("aria-busy");
    browseMsg.textContent = "";
    // Most events change no file: leave the rows, scroll and focus alone.
    const shown = JSON.stringify(tree);
    if (shown === browseShown) return;
    browseShown = shown;
    drawBrowseSummary(tree);

    const scroll = browseList.scrollTop;
    const activePath = browseList.querySelector(".browse-file.active")?.dataset.path;
    const focused = browseList.contains(document.activeElement) ? document.activeElement : null;
    const focusedPath = focused?.dataset.path;
    // The focused folder itself, or the one that holds the focused row or button; undefined at the root.
    const focusedFolder = focused?.closest("li[data-folder]")?.dataset.folder;
    const focusedMore = Boolean(focused?.closest(".browse-more"));
    const back = backFor.noteHeading.row;
    const backPath = back && browseList.contains(back) ? back.dataset.path : undefined;

    if (!tree.children?.length) {
      setPlaceholder(browseList, "No notes yet. Notes written to this vault are listed here.");
      if (focused) $("browseRefresh").focus({ preventScroll: true });
      return;
    }
    browseList.replaceChildren();
    // Rows to draw even past the shown count or inside a folder that was closed again.
    drawBrowseEntries(browseList, tree, [activePath, focusedPath, focusedFolder, backPath].filter(Boolean));
    const rows = [...browseList.querySelectorAll("li[data-path]")];
    const rowFor = (path) => rows.find((li) => li.dataset.path === path);
    rowFor(activePath)?.classList.add("active");
    browseList.scrollTop = scroll;
    const folder = [...browseList.querySelectorAll("li[data-folder]")].find((li) => li.dataset.folder === focusedFolder);
    if (focused) {
      // "Show more" gets focus back on its successor; what is gone hands it to its folder, then to Refresh.
      const list = focusedFolder === undefined ? browseList : folder?.querySelector("ul");
      const more = focusedMore ? list?.querySelector(":scope > .browse-more button") : null;
      (rowFor(focusedPath) || more || folder?.querySelector("summary") || $("browseRefresh")).focus({ preventScroll: true });
    }
    if (backPath !== undefined) backFor.noteHeading.row = rowFor(backPath) || back;
  }

  function isNote(node) {
    return node.type === "file" && node.name.endsWith(".md");
  }

  function countNotes(node) {
    if (node.type === "file") return isNote(node) ? 1 : 0;
    return (node.children || []).reduce((sum, child) => sum + countNotes(child), 0);
  }

  // The vault's note count, and how many notes there are of each type.
  function drawBrowseSummary(tree) {
    const types = new Map();
    let untyped = 0;
    const visit = (node) => {
      (node.children || []).forEach(visit);
      if (!isNote(node)) return;
      if (node.memoryType) types.set(node.memoryType, (types.get(node.memoryType) || 0) + 1);
      else untyped++;
    };
    visit(tree);
    const total = countNotes(tree);
    $("browseCount").textContent = `${total} note${total === 1 ? "" : "s"}`;
    const parts = [...types].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).map(([type, n]) => `${type} ${n}`);
    if (untyped) parts.push(`${untyped} without a type`);
    // No type at all: an older engine or an untyped vault, where the line would say nothing.
    $("browseTypes").textContent = types.size ? parts.join(" · ") : "";
    $("browseTypes").hidden = !types.size;
  }

  function browseSpan(text, className) {
    const span = document.createElement("span");
    span.className = className;
    span.textContent = text;
    return span;
  }

  // Folders first, then files, by name; BROWSE_PAGE at a time.
  function drawBrowseEntries(list, node, keep) {
    const entries = [...(node.children || [])]
      .sort((a, b) => (a.type === "dir" ? 0 : 1) - (b.type === "dir" ? 0 : 1) || a.name.localeCompare(b.name));
    const kept = entries.reduce((last, e, i) =>
      (keep.some((p) => p === e.path || p.startsWith(e.path + "/")) ? i + 1 : last), 0);
    const fill = (from, to) => {
      for (const e of entries.slice(from, to)) list.append(e.type === "dir" ? browseFolder(e, keep) : browseFile(e));
      if (to >= entries.length) return;
      const more = document.createElement("li");
      more.className = "browse-more";
      more.append(linkButton(`Show more (${entries.length - to} left)`, () => {
        more.remove();
        browseOpen.set(node.path, to + BROWSE_PAGE);
        fill(to, to + BROWSE_PAGE);
        const first = list.children[to];
        const target = first.querySelector("summary") || first;
        if (first === target && !target.hasAttribute("tabindex")) target.tabIndex = -1;
        target.focus();
      }));
      list.append(more);
    };
    fill(0, Math.max(browseOpen.get(node.path) || BROWSE_PAGE, kept));
  }

  // A folder starts closed, and its entries are drawn when it is first opened.
  function browseFolder(node, keep) {
    const li = document.createElement("li");
    li.className = "browse-folder";
    li.dataset.folder = node.path; // not data-path: rowFocus() would take it for a note row
    const details = document.createElement("details");
    const summary = document.createElement("summary");
    summary.append(browseSpan(node.name, "browse-name"), " ", browseSpan(String(countNotes(node)), "muted"));
    const list = document.createElement("ul");
    details.append(summary, list);
    details.open = browseOpen.has(node.path);
    if (details.open || keep.some((p) => p.startsWith(node.path + "/"))) drawBrowseEntries(list, node, keep);
    details.addEventListener("toggle", () => {
      if (!details.isConnected) return; // replaced by a redraw, or left with its vault
      if (!details.open) {
        browseOpen.delete(node.path);
        return;
      }
      if (!list.childElementCount) drawBrowseEntries(list, node, []);
      if (!browseOpen.has(node.path)) {
        browseOpen.set(node.path, Math.max(BROWSE_PAGE, list.querySelectorAll(":scope > li:not(.browse-more)").length));
      }
    });
    li.append(details);
    return li;
  }

  // Only a Markdown note opens; any other file is listed as plain text.
  function browseFile(node) {
    const li = document.createElement("li");
    li.append(browseSpan(node.name, "browse-name"));
    if (!isNote(node)) {
      li.className = "browse-other muted";
      return li;
    }
    li.className = "browse-file";
    li.dataset.path = node.path;
    if (node.memoryType) li.append(" ", browseSpan(node.memoryType, "badge"));
    activatable(li, () => {
      document.querySelectorAll(".result.active, .rule-item.active, .browse-file.active").forEach((x) => x.classList.remove("active"));
      li.classList.add("active");
      openNote(node.path, li);
      // Multi-column: the tree is below the first screen, so bring the note into view without moving focus.
      if (!oneColumn.matches) $("noteHeading").scrollIntoView({ block: "center" });
    });
    return li;
  }

  // ── vault health ──────────────────────────────────────────────────────
  // GET /api/v1/lint is engine-admin only and read-only. Paths and link targets are agent-supplied, so
  // rows are built with textContent only. Not reloaded on live events: a lint run is costly on a big vault.
  const healthList = $("healthList");
  const healthMsg = $("healthMsg");
  const HEALTH_LABELS = {
    "expired": "Expired",
    "expiring-soon": "Expiring soon",
    "dangling-contradicts": "Missing contradicted note",
    "contradiction": "Contradiction",
    "stale": "Stale",
    "pending-review": "Waiting for review",
    "broken-link": "Broken link",
    "duplicate": "Duplicate",
  };
  const healthLabel = (check) => HEALTH_LABELS[check] || String(check);
  const HEALTH_ROWS = 200; // drawn at first; "Show all" draws the rest

  let healthSeq = 0;
  let healthLoaded = false; // the engine answered (a report, or no access), so a reconnect does not ask again

  function showHealth(visible) {
    $("health").hidden = !visible;
    $("jumpHealth").hidden = !visible;
  }

  // Drop the rows and the count: an error must never read as a healthy vault.
  function healthFailed(msg) {
    healthList.replaceChildren();
    $("healthCount").textContent = "";
    healthMsg.textContent = msg;
  }

  async function loadHealth() {
    const seq = ++healthSeq;
    $("healthRefresh").disabled = true;
    try {
      const r = await api(`${base}/api/v1/lint`, { cache: "no-store" });
      if (seq !== healthSeq) return;
      if (r.status === 401) { showLocked(); return; }
      // Not an engine admin, or an engine without the route.
      if (r.status === 403 || r.status === 404) {
        showHealth(false);
        healthLoaded = true;
        return;
      }
      if (!r.ok) {
        const msg = await errorText(r, "vault health failed");
        if (seq !== healthSeq) return;
        showHealth(true);
        healthFailed(msg);
        return;
      }
      const j = await r.json();
      if (seq !== healthSeq) return;
      healthLoaded = true;
      showHealth(true);
      renderHealth(j);
    } catch (err) {
      if (seq !== healthSeq) return;
      // A pane still hidden stays hidden: the caller may not be an admin.
      healthFailed("vault health failed: " + err + " ");
      healthMsg.append(retryButton(() => { healthMsg.textContent = ""; loadHealth(); }));
    } finally {
      if (seq === healthSeq) $("healthRefresh").disabled = false;
    }
  }

  function healthRow(f) {
    const li = document.createElement("li");
    li.className = "result";
    const path = document.createElement("span");
    path.className = "path";
    path.textContent = String(f.path);
    const badge = document.createElement("span");
    badge.className = "badge warn";
    badge.textContent = healthLabel(f.check);
    const head = document.createElement("div");
    head.className = "result-head";
    head.append(path, badge);
    const message = document.createElement("div");
    message.className = "snippet";
    message.textContent = String(f.message);
    const fix = document.createElement("div");
    fix.className = "heading";
    fix.textContent = "Fix: " + f.fix;
    li.append(head, message, fix);
    activatable(li, () => {
      document.querySelectorAll(".result.active, .rule-item.active, .browse-file.active").forEach((x) => x.classList.remove("active"));
      li.classList.add("active");
      openNote(f.path, li);
      // Multi-column: the pane is below the first screen, so bring the note into view without moving focus.
      if (!oneColumn.matches) $("noteHeading").scrollIntoView({ block: "center" });
    });
    return li;
  }

  function renderHealth(j) {
    const findings = j.findings || [];
    const counts = new Map();
    for (const f of findings) counts.set(healthLabel(f.check), (counts.get(healthLabel(f.check)) || 0) + 1);
    $("healthCount").textContent = `${findings.length} finding${findings.length === 1 ? "" : "s"}`;
    healthMsg.textContent = [...counts].map(([label, n]) => `${label}: ${n}`).join(" · ");
    healthList.replaceChildren();
    if (!findings.length) {
      setPlaceholder(healthList, "No problems found.");
      return;
    }
    for (const f of findings.slice(0, HEALTH_ROWS)) healthList.append(healthRow(f));
    if (findings.length <= HEALTH_ROWS) return;
    const more = document.createElement("li");
    more.className = "empty";
    more.textContent = `Showing ${HEALTH_ROWS} of ${findings.length} findings. `;
    more.append(linkButton("Show all", () => {
      const rest = findings.slice(HEALTH_ROWS).map(healthRow);
      more.replaceWith(...rest);
      rest[0].focus(); // the clicked button is gone
    }));
    healthList.append(more);
  }

  $("healthRefresh").addEventListener("click", () => { healthMsg.textContent = ""; loadHealth(); });

  // ── audit log ─────────────────────────────────────────────────────────
  // GET /api/v1/audit is admin-only and read-only: newest first, filtered by agent, outcome and since,
  // paged with the `before` cursor. Agent ids, paths, targets and details are agent-supplied, so rows
  // are built with textContent only.
  const auditList = $("auditList");
  const auditMsg = $("auditMsg");
  const auditMore = $("auditMore");

  let auditSeq = 0;
  let auditCursor = null; // nextBefore of the last page, null at the end
  let auditShown = 0;
  let auditQuery = ""; // the filters of the rows on screen: "Older entries" pages these, not unsubmitted edits

  // The filter fields as query parameters, or null (with a message) when `since` is not a date.
  function auditFilterQuery() {
    const parts = ["limit=50"];
    const agent = $("auditAgent").value.trim();
    const outcome = $("auditOutcome").value;
    const since = $("auditSince").value;
    if (agent) parts.push("agent=" + encodeURIComponent(agent));
    if (outcome) parts.push("outcome=" + encodeURIComponent(outcome));
    if (since) {
      const d = new Date(since);
      if (isNaN(d.getTime())) { auditMsg.textContent = "since is not a valid date"; return null; }
      parts.push("since=" + encodeURIComponent(d.toISOString()));
    }
    return parts.join("&");
  }

  // Drop the rows and the cursor: the list shows `text` instead (a lock or an error, never "nothing here").
  function auditUnavailable(text) {
    auditList.removeAttribute("aria-busy");
    const li = setPlaceholder(auditList, text);
    $("auditCount").textContent = "";
    auditShown = 0;
    auditCursor = null;
    auditMore.hidden = true;
    return li;
  }

  async function loadAudit(append) {
    if (append && auditCursor == null) return;
    const query = append ? auditQuery : auditFilterQuery();
    if (query == null) return;
    const seq = ++auditSeq;
    const url = `${base}/api/v1/audit?${query}` + (append ? "&before=" + encodeURIComponent(auditCursor) : "");
    auditMore.disabled = true;
    try {
      const r = await api(url, { cache: "no-store" });
      if (seq !== auditSeq) return;
      if (r.status === 401) { showLocked(); return; }
      if (r.status === 403) {
        // A non-admin key still works in the other panes: leave the status pill alone.
        auditMsg.textContent = "";
        auditUnavailable("Admin key needed. The audit log is for engine admins; enter an admin API key above. ")
          .append(keyButton());
        return;
      }
      if (!r.ok) {
        const msg = await errorText(r, "audit log failed");
        if (seq !== auditSeq) return;
        auditMsg.textContent = msg;
        // A failed first page must not leave the list saying "Loading..." (or showing the previous filter's rows).
        if (!append) auditUnavailable("The audit log could not be loaded.");
        return;
      }
      const j = await r.json();
      if (seq !== auditSeq) return;
      if (!append) auditQuery = query;
      renderAudit(j, append);
    } catch (err) {
      if (seq !== auditSeq) return;
      auditMsg.textContent = "audit log failed: " + err;
      if (!append) auditUnavailable("The audit log could not be loaded.");
    } finally {
      if (seq === auditSeq) auditMore.disabled = false;
    }
  }

  function auditRow(e) {
    const li = document.createElement("li");
    li.className = "audit-item";
    const when = document.createElement("span");
    when.className = "when";
    // The trail spans days, so show the date as well as the time.
    when.textContent = typeof e.tsMs === "number" ? new Date(e.tsMs).toLocaleString() : String(e.ts || "");
    if (e.ts) when.title = String(e.ts);
    const agent = document.createElement("span");
    agent.className = "agent " + colorFor(e.agentId);
    agent.textContent = String(e.agentId ?? "");
    const tool = document.createElement("span");
    tool.className = "verb";
    tool.textContent = String(e.tool ?? "");
    const outcome = String(e.outcome ?? "");
    const badge = document.createElement("span");
    badge.className = "badge outcome outcome-" + outcome.toLowerCase().replace(/[^a-z_]/g, "");
    badge.textContent = outcome;
    const head = document.createElement("div");
    head.className = "audit-head";
    head.append(when, agent, tool, badge);
    li.append(head);
    const where = e.path || e.target;
    if (where) {
      const p = document.createElement("div");
      p.className = "path";
      p.textContent = e.path && e.target ? `${e.path} → ${e.target}` : String(where);
      li.append(p);
    }
    if (Array.isArray(e.paths) && e.paths.length) {
      const p = document.createElement("div");
      p.className = "path";
      const rest = e.paths.length - 10;
      p.textContent = e.paths.slice(0, 10).join(", ") + (rest > 0 ? ` and ${rest} more` : "");
      li.append(p);
    }
    if (e.detail) {
      const d = document.createElement("div");
      d.className = "muted detail";
      d.textContent = String(e.detail);
      li.append(d);
    }
    return li;
  }

  function renderAudit(j, append) {
    const entries = j.entries || [];
    const total = typeof j.total === "number" ? j.total : entries.length;
    auditList.removeAttribute("aria-busy");
    if (!append) { auditList.replaceChildren(); auditShown = 0; }
    for (const e of entries) auditList.append(auditRow(e));
    auditShown += entries.length;
    if (!auditShown) setPlaceholder(auditList, "No audit entries match these filters.");
    $("auditCount").textContent = `${auditShown} of ${total}`;
    auditMsg.textContent = j.skipped > 0
      ? `${j.skipped} unreadable line${j.skipped === 1 ? " was" : "s were"} skipped`
      : "";
    auditCursor = j.nextBefore != null ? j.nextBefore : null;
    auditMore.hidden = auditCursor == null;
  }

  $("auditFilters").addEventListener("submit", (ev) => { ev.preventDefault(); auditMsg.textContent = ""; loadAudit(false); });
  $("auditRefresh").addEventListener("click", () => { auditMsg.textContent = ""; loadAudit(false); });
  auditMore.addEventListener("click", () => loadAudit(true));

  function onEvent(ev) {
    const tool = (ev.data || {}).tool;
    // The socket carries every readable vault: another one's event only updates its waiting count.
    if (ev.data?.vault && vaultId && ev.data.vault !== vaultId) {
      if (ev.type === "index.updated" || tool === "memory.review" || tool === "remember") scheduleVaultCount(ev.data.vault);
      return;
    }
    switch (ev.type) {
      case "agent.activity":
      case "conflict":
      case "commit.created":
        // addItem de-dupes by commit id, so an MCP write (agent.activity + commit.created)
        // appears once, while API/watcher commits (commit.created only) still show.
        addItem(ev);
        if (tool === "memory.review" || tool === "remember") scheduleReview();
        // Sync's own conflict events carry no path (addItem drops them), so reload the pane on any.
        if (ev.type === "conflict" || (ev.type === "commit.created" && tool === "resolve")) scheduleConflicts();
        if (touchesTrash(ev)) scheduleTrash();
        scheduleRules();
        scheduleBrowse();
        break;
      case "sync.finished":
        scheduleConflicts();
        scheduleRules();
        scheduleBrowse();
        // A pull publishes no commit.created: a delete or restore made on another device lands here.
        scheduleTrash();
        break;
      case "index.updated":
        refreshIndexInfo();
        scheduleReview();
        // The rule book is read from the search index, which trails the commit.
        scheduleRules();
        scheduleBrowse(); // so are the tree's memory types
        break;
      case "engine.status":
        // no-op visual; connection pill already reflects it
        break;
    }
  }

  async function refreshIndexInfo() {
    const engine = base, vault = vaultId;
    try {
      const r = await api(`${base}/api/v1/index/status`);
      if (r.ok) {
        const j = await r.json();
        if (base !== engine || vaultId !== vault) return;
        $("indexInfo").textContent = `${j.docCount} chunks indexed · ${j.model}`;
      }
    } catch (_) {}
  }

  function connectWs() {
    const wsUrl = base.replace(/^http/, "ws") + "/api/v1/events";
    // A browser cannot send a header on a WebSocket: the key goes as an offered subprotocol.
    ws = apiKey ? new WebSocket(wsUrl, ["svod.events", "svod.key." + apiKey]) : new WebSocket(wsUrl);
    // Loaded once the socket is open, so a commit made meanwhile arrives live and is skipped by id.
    ws.onopen = () => loadChanges();
    ws.onmessage = (m) => { try { onEvent(JSON.parse(m.data)); } catch (_) {} };
    ws.onclose = () => { setConnected(false); scheduleReconnect(); };
    ws.onerror = () => { try { ws.close(); } catch (_) {} };
  }

  function scheduleReconnect() {
    clearTimeout(reconnectTimer);
    reconnectTimer = setTimeout(connect, 1500);
  }

  // ── vaults ────────────────────────────────────────────────────────────
  const vaultCounts = new Map(); // id → memories waiting for review
  const countSeqs = new Map(); // id → its latest count request
  const countTimers = new Map(); // id → a scheduled count refresh
  let countSeq = 0;
  let vaultSeq = 0;
  const diffPlaceholder = $("diff").innerHTML;

  // Fetch the vault list and settle which vault to use. false: stop connecting (locked, or superseded).
  async function loadVaults() {
    const seq = ++vaultSeq;
    let listed = null;
    try {
      const r = await send(`${base}/api/v1/vaults`, { cache: "no-store" });
      if (seq !== vaultSeq) return false;
      if (r.status === 401) { showLocked(); return false; }
      if (r.ok) listed = (await r.json()).vaults || [];
    } catch (_) {}
    if (seq !== vaultSeq) return false;
    // No list: keep the current vault. An older engine offers no choice, but a failed refresh must not
    // take away a picker that already names the vault on screen.
    if (!listed) {
      if (!vaults.some((v) => v.id === vaultId)) hideVaultPicker();
      return true;
    }
    const has = (id) => listed.some((v) => v.id === id);
    // While no vault is named, requests go to the default one: work typed there keeps us on it.
    const defaultId = listed.find((v) => v.default)?.id;
    const current = vaultId || (hasUnsavedWork() ? defaultId : "") || noteTarget?.vault;
    const next = [current, sessionStorage.getItem(vaultStoreKey()), defaultId]
      .find((id) => id && has(id)) || listed[0]?.id || "";
    const changed = next !== vaultId;
    if (changed) {
      // Naming the default vault stays in the same vault, so typed work is still valid there.
      const sameVault = !vaultId && next === defaultId;
      resetVaultState(sameVault);
      if (!sameVault) showLoading();
    }
    vaults = listed;
    vaultId = next;
    drawVaultPicker();
    // A search sent before the vault was settled may have asked another one.
    if (changed && currentSearch) runSearch(null, true);
    return true;
  }

  function hideVaultPicker() {
    vaults = [];
    vaultCounts.clear();
    countSeqs.clear();
    for (const t of countTimers.values()) clearTimeout(t);
    countTimers.clear();
    $("vaultPicker").hidden = true;
    document.documentElement.classList.remove("multi-vault");
  }

  // Vault names are set through textContent only.
  function drawVaultPicker() {
    const picker = $("vaultPicker");
    // Keep the options when the ids are the same, so an open picker is not rebuilt.
    if (JSON.stringify([...picker.options].map((o) => o.value)) !== JSON.stringify(vaults.map((v) => v.id))) {
      picker.replaceChildren(...vaults.map((v) => {
        const o = document.createElement("option");
        o.value = v.id;
        return o;
      }));
    }
    labelVaultPicker();
    picker.value = vaultId;
    const many = vaults.length > 1;
    picker.hidden = !many;
    document.documentElement.classList.toggle("multi-vault", many);
  }

  function labelVaultPicker() {
    for (const o of $("vaultPicker").options) {
      const v = vaults.find((x) => x.id === o.value);
      if (!v) continue;
      const name = v.name || v.id;
      const twin = vaults.some((x) => x.id !== v.id && (x.name || x.id) === name);
      const n = vaultCounts.get(v.id);
      o.textContent = name + (twin ? ` (${v.id})` : "") + (n > 0 ? ` · ${n} waiting` : "");
    }
  }

  function setVaultCount(id, n) {
    if (typeof n === "number") vaultCounts.set(id, n);
    else vaultCounts.delete(id);
    labelVaultPicker();
  }

  async function loadVaultCount(id) {
    const seq = ++countSeq;
    countSeqs.set(id, seq);
    let total = null;
    try {
      const r = await send(`${base}/api/v1/memory/review?limit=1&vault=${encodeURIComponent(id)}`, { cache: "no-store" });
      if (r.ok) total = (await r.json()).total;
    } catch (_) {}
    if (countSeqs.get(id) === seq) setVaultCount(id, total);
  }

  // The current vault's count comes from its review list.
  function loadVaultCounts() {
    if (vaults.length < 2) return;
    for (const v of vaults) if (v.id !== vaultId) loadVaultCount(v.id);
  }

  function scheduleVaultCount(id) {
    if (vaults.length < 2 || !vaults.some((v) => v.id === id)) return;
    clearTimeout(countTimers.get(id));
    countTimers.set(id, setTimeout(() => { countTimers.delete(id); loadVaultCount(id); }, 2000));
  }

  // Drop everything that belongs to the vault (or engine) being left. The lists themselves are
  // emptied by showLoading(), which also abandons a running batch. `keepDrafts` is for the same vault
  // getting its name: replies still in flight are dropped, typed work is not.
  function resetVaultState(keepDrafts = false) {
    reviewed.clear();
    reviewBusy.clear();
    conflictBusy.clear();
    trashBusy.clear();
    if (!keepDrafts) {
      reviewEdits.clear();
      conflictDrafts.clear();
      openConflict = null;
      browseOpen.clear();
      resetReviewFilter();
    }
    reviewMsg.textContent = "";
    conflictMsg.textContent = "";
    trashMsg.textContent = "";
    rulesMsg.textContent = "";
    browseMsg.textContent = "";
    auditMsg.textContent = "";
    hideRevert();
    resetRetire();
    // Replies still in flight for the note, diff and search must not draw.
    noteSeq++;
    diffSeq++;
    searchSeq++;
    $("note").classList.add("hidden");
    $("notePath").textContent = "";
    renderExclusions([]);
    $("noteMeta").textContent = "";
    $("noteContent").textContent = "";
    $("noteContent").setAttribute("aria-label", "Note content");
    $("noteContent").removeAttribute("aria-busy");
    $("noteHistory").innerHTML = "";
    $("noteLinks").textContent = "";
    $("noteLinks").hidden = true;
    $("noteCopy").hidden = true;
    $("noteCopyMsg").textContent = "";
    resetRecalls();
    $("diff").innerHTML = diffPlaceholder;
    $("diff").setAttribute("aria-label", "Diff");
    $("diff").removeAttribute("aria-busy");
    $("diffPath").textContent = "";
    for (const back of Object.values(backFor)) {
      back.row = null;
      $(back.btn).hidden = true;
    }
    showHidden = false;
    searchResults.innerHTML = "";
    searchStatus.textContent = "";
    $("indexInfo").textContent = "";
    feed.replaceChildren();
    shownCommits.clear();
    if (feedEmpty) {
      feedEmpty.textContent = feedWatching;
      feed.append(feedEmpty);
    }
  }

  function hasUnsavedWork() {
    return bulkRunning || conflictDrafts.size > 0 ||
      [...reviewEdits.values()].some((e) => e.text !== null) ||
      [...reviewReasons.values()].some((t) => t.trim()) ||
      !!$("noteRetireReason").value.trim();
  }

  $("vaultPicker").addEventListener("change", () => {
    const picker = $("vaultPicker");
    if (picker.value === vaultId) return;
    if (hasUnsavedWork() && !window.confirm(
      "Switch vaults? Unsaved corrections, merges and typed reasons are discarded, and a running batch stops.")) {
      picker.value = vaultId;
      return;
    }
    vaultId = picker.value;
    sessionStorage.setItem(vaultStoreKey(), vaultId);
    resetVaultState();
    showLoading();
    // Offline, the next connect() loads. The socket stays: it already carries every readable vault.
    if (!wasOnline) return;
    refreshIndexInfo();
    loadChanges(); // the socket stays open, so its onopen does not refill the feed
    loadReview();
    loadConflicts();
    loadTrash();
    loadRules();
    loadBrowse();
    loadAudit(false);
    loadHealth();
    loadVaultCounts();
    if (currentSearch) runSearch(null, true);
  });

  // ── locked / loading placeholders ─────────────────────────────────────
  // A pane must never claim "nothing here" when it could not load: a 401 shows that a key is needed.
  const feedWatching = feedEmpty ? feedEmpty.textContent : "";

  function setPlaceholder(list, text) {
    list.innerHTML = "";
    const li = document.createElement("li");
    li.className = "empty";
    li.textContent = text;
    list.append(li);
    return li;
  }

  // An inline, link-styled button inside a pane's message text.
  function linkButton(text, onClick) {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "ghost linkish";
    b.textContent = text;
    b.addEventListener("click", onClick);
    return b;
  }

  function keyButton() {
    return linkButton("Enter API key", () => keyEl.focus());
  }

  // Drop the review, conflict, trash, rules, browse and audit lists' rows and counts. A list reply still in flight (for the previous engine or key)
  // must not draw rows back over what replaces them.
  function resetLists() {
    reviewSeq++;
    decidedSeq++;
    $("decidedCount").textContent = "";
    conflictSeq++;
    trashSeq++;
    rulesSeq++;
    rulesShown = null; // a reconnect draws again
    clearTimeout(rulesTimer);
    $("rulesCount").textContent = "";
    browseSeq++;
    browseShown = null;
    clearTimeout(browseTimer);
    $("browseCount").textContent = "";
    $("browseTypes").textContent = "";
    $("browseTypes").hidden = true;
    auditSeq++;
    healthSeq++;
    healthLoaded = false;
    healthList.replaceChildren();
    $("healthCount").textContent = "";
    healthMsg.textContent = "";
    $("healthRefresh").disabled = false;
    showHealth(false);
    changesSeq++;
    auditCursor = null;
    auditShown = 0;
    auditMore.hidden = true;
    clearTimeout(reviewTimer);
    clearTimeout(conflictTimer);
    clearTimeout(trashTimer);
    reviewItems.clear();
    openReview = null; // its text belongs to the previous engine or key
    reviewDetail = null;
    reviewNotice = "";
    reviewEditView = null;
    // Typed corrections stay: a rejected key or a reconnect must not lose them. Untouched editors go.
    for (const [path, entry] of [...reviewEdits]) if (entry.text === null) reviewEdits.delete(path);
    reviewDetailSeq++;
    bulkSeq++;
    bulkRunning = false;
    reviewSelected.clear();
    reviewReasons.clear();
    syncReviewBulk();
    reviewTotal = 0;
    syncReviewFilter(); // the chosen filter stays
    conflictItems.clear();
    $("reviewCount").textContent = "";
    document.title = reviewTitle(0);
    $("jumpReviewCount").textContent = "";
    $("conflictCount").textContent = "";
    $("trashCount").textContent = "";
    $("auditCount").textContent = "";
  }

  function showLocked() {
    vaultSettled = false;
    const text = apiKey
      ? "The API key was rejected. Enter another above to load this."
      : "API key needed. Enter an API key above to load this.";
    // Every 401 path lands here, so the pill never says "connected" over a locked pane.
    statusEl.textContent = apiKey ? "key rejected" : "API key needed";
    statusEl.className = "status off";
    hideVaultPicker();
    resetLists();
    for (const list of [reviewList, decidedList, conflictList, trashList, rulesList, browseList, auditList]) {
      list.removeAttribute("aria-busy");
      const mark = rowFocus(list);
      const held = !mark && list.contains(document.activeElement); // on a folder or a button that is in no row
      setPlaceholder(list, text + " ").append(keyButton());
      settleFocus(list, mark, keyEl); // lands on the key button just added
      if (held) list.querySelector(".empty button").focus({ preventScroll: true });
    }
    if (feedEmpty && feedEmpty.isConnected) {
      feedEmpty.textContent = text + " ";
      feedEmpty.append(keyButton());
    }
  }

  function showLoading() {
    resetLists();
    for (const list of [reviewList, decidedList, conflictList, trashList, rulesList, browseList, auditList]) {
      setPlaceholder(list, "Loading...");
      list.setAttribute("aria-busy", "true");
    }
    shownCommits.clear();
    if (feedEmpty) {
      feedEmpty.textContent = feedWatching;
      feed.replaceChildren(feedEmpty);
    }
  }

  // Only the latest connect() goes on: an engine or key change must not leave two sockets.
  let connectSeq = 0;
  async function connect() {
    const seq = ++connectSeq;
    vaultSeq++; // a vault list still in flight is for the previous engine or key
    vaultSettled = false;
    try {
      const r = await fetch(`${base}/ready`, { cache: "no-store" });
      if (seq !== connectSeq) return;
      if (!r.ok) throw new Error("not ready");
      setConnected(true);
      // /ready is open; this one says whether the engine accepts us. Without a key the socket
      // would only be refused and retried every 1.5 s.
      const probe = await api(`${base}/api/v1/index/status`, { cache: "no-store" });
      if (seq !== connectSeq) return;
      if (probe.status === 401) {
        showLocked();
        return;
      }
      // A reconnect that is now accepted must not leave the feed saying a key is needed.
      if (feedEmpty && feedEmpty.isConnected) feedEmpty.textContent = feedWatching;
      const usable = await loadVaults();
      if (seq !== connectSeq || !usable) return;
      vaultSettled = true;
      refreshIndexInfo();
      loadReview();
      loadConflicts();
      loadAudit(false);
      if (!healthLoaded) loadHealth();
      loadTrash();
      loadRules();
      loadBrowse();
      loadVaultCounts();
      // An empty status means a vault or engine switch cleared the search and nothing has repeated it
      // yet: the switch was made offline, or this engine lists no vaults.
      if (currentSearch && !searchStatus.textContent) runSearch(null, true);
      followNoteLink();
      connectWs();
    } catch (e) {
      if (seq !== connectSeq) return;
      setConnected(false);
      scheduleReconnect();
    }
  }

  function esc(s) {
    return String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  }

  endpointEl.addEventListener("change", () => {
    base = endpointEl.value.trim().replace(/\/$/, "");
    localStorage.setItem(endpointKey, base);
    apiKey = sessionStorage.getItem(keyStoreKey()) || "";
    keyEl.value = apiKey;
    vaultId = ""; // the new engine's vaults are not known yet
    rulesMsg.textContent = "";
    hideVaultPicker();
    hideRevert(); // the shown version belongs to the previous engine
    resetVaultState(); // so do acted-on rows, drafts, messages and whatever is open
    // Its rows too: a resolve clicked on one would be sent to the new engine. A list request still
    // in flight to the old engine must not draw them back.
    showLoading();
    // Without dropping onclose, the old socket's close schedules a second connect(): two live sockets.
    clearTimeout(reconnectTimer);
    if (ws) try { ws.onclose = null; ws.close(); } catch (_) {}
    connect();
  });
  keyEl.addEventListener("change", () => {
    apiKey = keyEl.value.trim();
    if (apiKey) sessionStorage.setItem(keyStoreKey(), apiKey);
    else sessionStorage.removeItem(keyStoreKey());
    clearTimeout(reconnectTimer);
    if (ws) try { ws.onclose = null; ws.close(); } catch (_) {}
    hideVaultPicker(); // the listed vaults are those the previous key can read
    showLoading();
    connect();
  });
  $("retry").addEventListener("click", connect);
  $("searchForm").addEventListener("submit", runSearch);
  $("reviewRefresh").addEventListener("click", () => { reviewMsg.textContent = ""; loadReview(); loadVaultCounts(); });
  $("conflictRefresh").addEventListener("click", () => { conflictMsg.textContent = ""; loadConflicts(); });
  $("trashRefresh").addEventListener("click", () => { trashMsg.textContent = ""; loadTrash(); });
  $("rulesRefresh").addEventListener("click", () => { rulesMsg.textContent = ""; loadRules(); });
  $("browseRefresh").addEventListener("click", () => { browseMsg.textContent = ""; loadBrowse(); });
  $("searchMode").addEventListener("change", () => {
    if ($("searchQuery").value.trim()) runSearch();
  });

  readNoteLink();
  readReviewLink();
  connect();
})();
