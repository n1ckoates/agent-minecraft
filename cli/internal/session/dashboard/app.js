"use strict";
const byId = (id) => document.getElementById(id);
const clone = (id) => byId(id).content.firstElementChild.cloneNode(true);
const views = new Map();
let paused = false,
  revision = "",
  events = [];
const filter = byId("filter");

function request(path, headers = {}) {
  return fetch(path, {
    headers: { "X-Agent-Minecraft": "dashboard", ...headers },
    signal: AbortSignal.timeout(6000),
  });
}

async function stream(name, card) {
  const img = card.querySelector("img"),
    label = card.querySelector("span");
  img.alt = "Live view of " + name;
  while (card.isConnected) {
    if (paused || document.hidden) {
      await new Promise((resolve) => setTimeout(resolve, 300));
      continue;
    }
    try {
      const result = await request("/frame/" + name);
      if (!result.ok) throw new Error();
      const blob = await result.blob();
      if (!blob.size) throw new Error();
      const next = URL.createObjectURL(blob);
      if (img.src) URL.revokeObjectURL(img.src);
      img.src = next;
      await img.decode();
      label.hidden = true;
      card.classList.remove("waiting");
    } catch {
      label.hidden = false;
      card.classList.add("waiting");
      await new Promise((resolve) => setTimeout(resolve, 1200));
    }
  }
  if (img.src) URL.revokeObjectURL(img.src);
}

function showSessions(sessions) {
  for (const [name, card] of views) {
    if (
      !sessions.some(
        (s) => s.name === name && String(s.pid) === card.dataset.pid
      )
    ) {
      card.remove();
      views.delete(name);
    }
  }
  for (const { name, pid } of sessions) {
    if (views.has(name)) continue;
    const card = clone("view");
    card.dataset.pid = pid;
    card.classList.add("waiting");
    card.querySelector("b").textContent = name;
    const button = card.querySelector("button");
    button.onclick = () => {
      for (const other of views.values()) {
        if (other !== card) {
          other.classList.remove("large");
          other.querySelector("button").textContent = "Expand";
        }
      }
      button.textContent = card.classList.toggle("large")
        ? "Restore"
        : "Expand";
      card.scrollIntoView({ block: "nearest" });
    };
    views.set(name, card);
    byId("views").append(card);
    stream(name, card);
  }
  byId("empty").hidden = !!views.size;
  byId("count").textContent = views.size;
  byId("pause").disabled = !views.size;
  for (const card of views.values())
    card.querySelector("button").hidden = views.size < 2;
  updateFilters();
}

function updateFilters() {
  const names = new Set([...views.keys(), ...events.map((e) => e.session)]);
  for (const name of names) {
    if (![...filter.options].some((o) => o.value === name))
      filter.add(new Option(name, name));
  }
  for (const o of [...filter.options])
    if (o.value && !names.has(o.value)) o.remove();
}

function showActivity() {
  const feed = byId("feed");
  const existing = new Map(
    [...feed.children].map((row) => [row.dataset.id, row])
  );
  for (const e of events) {
    if (filter.value && filter.value !== e.session) continue;
    const id = String(e.id);
    let row = existing.get(id);
    existing.delete(id);
    if (!row) {
      row = clone("event");
      row.dataset.id = id;
      row.querySelector("time").textContent = new Date(e.started)
        .toTimeString()
        .slice(0, 8);
      row.querySelector("b").textContent = e.session;
      row.querySelector("code").textContent = e.command;
      feed.prepend(row);
    }
    const badge = row.querySelector("span");
    badge.className = badge.textContent = e.status;
    const output = row.querySelector("pre");
    function expand() {
      if (!row.open) return;
      try {
        output.textContent = JSON.stringify(JSON.parse(e.output), null, 2);
      } catch {
        output.textContent =
          e.output || (e.status === "running" ? "Running…" : "No result");
      }
    }
    row.ontoggle = expand;
    expand();
  }
  for (const row of existing.values()) row.remove();
  byId("quiet").hidden = !!feed.childElementCount;
}

byId("pause").onclick = () => {
  paused = !paused;
  byId("pause").textContent = paused ? "Resume views" : "Pause views";
};
filter.onchange = () => {
  byId("feed").replaceChildren();
  showActivity();
};

async function poll() {
  const status = byId("status");
  try {
    const sessions = await request("/sessions");
    showSessions((await sessions.json()).sessions);
    status.textContent = "Connected";
    status.className = "";
  } catch {
    status.textContent = "Reconnecting…";
    status.className = "off";
  }
  setTimeout(poll, 1500);
}
async function activity() {
  try {
    const result = await request(
      "/activity",
      revision ? { "If-None-Match": revision } : {}
    );
    if (result.ok) {
      events = (await result.json()) || [];
      revision = result.headers.get("ETag");
      updateFilters();
      showActivity();
    }
  } catch {
    revision = "";
  }
  setTimeout(activity, 500);
}
poll();
activity();
