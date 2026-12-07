"use strict";

const $ = id => document.getElementById(id);
const api = "/admin/tracks/api/tracks";
let token = "", view = "active", offset = 0, pageNumber = 1;
let generation = 0, searchTimer, selected, uploading = false;
const previousOffsets = [];

function signedOut(message = "") {
  token = "";
  generation++;
  clearTimeout(searchTimer);
  selected = null;
  $("details").close();
  $("workspace").hidden = $("logout").hidden = true;
  $("login").hidden = false;
  $("rows").replaceChildren();
  $("detail-name").textContent = $("metadata").textContent = $("new-name").value = "";
  $("shape").getContext("2d").clearRect(0, 0, $("shape").width, $("shape").height);
  $("uploads").replaceChildren();
  $("uploads").hidden = true;
  $("query").value = $("secret").value = "";
  $("login-status").textContent = message;
  $("secret").focus();
}

async function request(path, options = {}) {
  const credential = token;
  const response = await fetch(path, {...options, credentials: "omit", cache: "no-store",
    headers: {...options.headers, Authorization: "Bearer " + credential}});
  if (credential !== token) throw new Error("登录状态已改变。");
  if (response.status === 401) {
    signedOut("管理员密钥无效，请重新输入。");
    throw new Error("管理员密钥无效。");
  }
  if (!response.ok) {
    const detail = await response.text();
    if (detail === "archived_track") throw new Error("轨迹已归档，请先在「已归档」中恢复。");
    if (detail === "another_copy_shared") throw new Error("同一 GPX 已有共享副本。");
    const messages = {400:"请检查输入或 GPX 格式。", 404:"轨迹已不存在。", 413:"文件超过 8 MiB。", 503:"轨迹库暂时不可用。"};
    throw new Error(messages[response.status] || "请求失败，请重试。");
  }
  return response;
}

const km = m => (m / 1000).toLocaleString("zh-CN", {maximumFractionDigits: 2}) + " km";
const ascent = m => m == null ? "未知" : m.toLocaleString("zh-CN") + " m";
const visibility = row => row.archived ? "已归档" : row.shared ? "已共享" : "私有";

function renderRows(rows) {
  $("rows").replaceChildren();
  for (const row of rows) {
    const tr = $("rows").insertRow();
    for (const value of [row.name, row.owner, km(row.length_m), ascent(row.ascent_m)]) {
      tr.insertCell().textContent = value;
    }
    const tag = document.createElement("span");
    tag.className = row.shared ? "tag shared" : "tag";
    tag.textContent = visibility(row);
    tr.insertCell().append(tag);
    const button = document.createElement("button");
    button.textContent = "管理";
    button.setAttribute("aria-label", "管理 " + row.name);
    button.onclick = () => openDetails(row);
    tr.insertCell().append(button);
  }
}

function resetPage() {
  previousOffsets.length = 0;
  offset = 0;
  pageNumber = 1;
}

async function refresh() {
  const current = ++generation;
  const params = new URLSearchParams({q: $("query").value.trim(), view, offset});
  $("prev").disabled = $("next").disabled = true;
  $("list-status").textContent = "正在读取…";
  try {
    const data = await (await request(api + "?" + params)).json();
    if (current !== generation) return;
    if (!data.tracks.length && previousOffsets.length) {
      offset = previousOffsets.pop(); pageNumber--;
      return refresh();
    }
    renderRows(data.tracks);
    $("page").textContent = "第 " + pageNumber + " 页";
    $("next").disabled = !data.has_more;
    $("prev").disabled = !previousOffsets.length;
    $("list-status").textContent = data.tracks.length ? "" : ($("query").value ? "没有匹配的轨迹。" : "当前列表中还没有轨迹。");
    $("workspace").hidden = $("logout").hidden = false;
    $("login").hidden = true;
  } catch (error) {
    if (current !== generation) return;
    renderRows([]);
    $("page").textContent = "";
    ($("login").hidden ? $("list-status") : $("login-status")).textContent = error.message;
  }
}

$("login-form").onsubmit = async event => {
  event.preventDefault();
  token = $("secret").value.trim();
  $("login-status").textContent = "正在连接…";
  resetPage();
  setView("active");
  await refresh();
  if ($("login").hidden) $("secret").value = "";
};
$("logout").onclick = () => signedOut();
function setView(value) {
  view = value;
  for (const b of document.querySelectorAll("[data-view]")) b.setAttribute("aria-pressed", String(b.dataset.view === view));
}
for (const b of document.querySelectorAll("[data-view]")) {
  b.onclick = () => { setView(b.dataset.view); resetPage(); refresh(); };
}
$("query").oninput = () => {
  clearTimeout(searchTimer);
  generation++;
  searchTimer = setTimeout(() => { resetPage(); refresh(); }, 180);
};
$("next").onclick = () => { previousOffsets.push(offset); offset += $("rows").rows.length; pageNumber++; refresh(); };
$("prev").onclick = () => { offset = previousOffsets.pop(); pageNumber--; refresh(); };

async function upload(files) {
  if (uploading || !files.length || !token) return;
  const credential = token;
  uploading = true;
  $("pick").disabled = true;
  $("uploads").replaceChildren();
  $("uploads").hidden = false;
  try {
    for (const file of files) {
      if (token !== credential) break;
      const item = document.createElement("li");
      $("uploads").append(item);
      item.textContent = file.name + " · 正在上传…";
      try {
        if (!/\.gpx$/i.test(file.name)) throw new Error("请选择 .gpx 文件。");
        if (file.size > 8 * 1024 * 1024) throw new Error("文件超过 8 MiB。");
        const res = await request(api + "?" + new URLSearchParams({filename:file.name}), {method:"POST", body:file});
        const data = await res.json();
        item.textContent = file.name + (data.already_present ? " · 已在库中" : " · 上传成功");
      } catch (error) { item.textContent = file.name + " · " + error.message; }
    }
    if (token === credential) { resetPage(); await refresh(); }
  } finally { uploading = false; $("pick").disabled = false; }
}
$("pick").onclick = () => $("files").click();
$("files").onchange = () => { const files = Array.from($("files").files); $("files").value = ""; upload(files); };
$("drop").ondragover = event => { event.preventDefault(); $("drop").classList.add("over"); };
$("drop").ondragleave = () => $("drop").classList.remove("over");
$("drop").ondrop = event => {
  event.preventDefault();
  $("drop").classList.remove("over");
  upload(Array.from(event.dataTransfer.files));
};

function drawShape(geometry) {
  const canvas = $("shape"), ctx = canvas.getContext("2d");
  const w = canvas.width, h = canvas.height;
  ctx.clearRect(0, 0, w, h);
  const lines = geometry.type === "LineString" ? [geometry.coordinates] : geometry.coordinates;
  const origin = lines[0]?.[0];
  if (!origin) return;
  const cos = Math.max(.01, Math.cos(origin[1] * Math.PI / 180));
  let xmin = Infinity, xmax = -Infinity, ymin = Infinity, ymax = -Infinity;
  const projected = lines.map(line => {
    let previous = origin[0];
    return line.map(([lon, lat]) => {
      previous += ((lon - previous + 540) % 360 + 360) % 360 - 180;
      const x = (previous - origin[0]) * cos;
      xmin = Math.min(xmin,x); xmax = Math.max(xmax,x);
      ymin = Math.min(ymin,lat); ymax = Math.max(ymax,lat);
      return [x,lat];
    });
  });
  const scale = Math.min((w-36)/Math.max(xmax-xmin,1e-8), (h-36)/Math.max(ymax-ymin,1e-8));
  ctx.strokeStyle = "#26734d"; ctx.lineWidth = 4; ctx.lineJoin = ctx.lineCap = "round";
  ctx.beginPath();
  for (const line of projected) line.forEach(([x,y], i) => {
    const px = w/2 + (x-(xmin+xmax)/2)*scale, py = h/2 - (y-(ymin+ymax)/2)*scale;
    if (i === 0) ctx.moveTo(px,py); else ctx.lineTo(px,py);
  });
  ctx.stroke();
}

function showMetadata(row) {
  $("detail-name").textContent = $("new-name").value = row.name;
  $("metadata").textContent = [row.owner, visibility(row), km(row.length_m), "爬升 " + ascent(row.ascent_m)].join(" · ");
  $("sharing").hidden = row.archived;
  $("sharing").textContent = row.shared ? "取消共享" : "共享给已配对账号";
  $("archive").textContent = row.archived ? "恢复入库" : "归档轨迹";
}
async function openDetails(row) {
  selected = row;
  showMetadata(row);
  $("detail-status").textContent = "";
  $("shape").getContext("2d").clearRect(0, 0, $("shape").width, $("shape").height);
  $("shape").setAttribute("aria-busy", "true");
  $("details").showModal();
  try {
    const geometry = await (await request(api + "/" + row.id + "/shape")).json();
    if (selected === row) drawShape(geometry);
  } catch (error) { if (selected === row) $("detail-status").textContent = "预览加载失败。" + error.message; }
  finally { if (selected === row) $("shape").setAttribute("aria-busy", "false"); }
}
$("close").onclick = () => $("details").close();
$("details").onclose = () => { selected = null; };

async function change(action, name) {
  const row = selected;
  if (!row) return;
  const controls = Array.from($("details").querySelectorAll("button"));
  for (const button of controls) button.disabled = true;
  try {
    await request(api + "/" + row.id, {method:"PATCH", headers:{"Content-Type":"application/json"},
      body:JSON.stringify({action,name})});
    if (selected === row) {
      if (action === "rename") row.name = name.trim().replace(/\s+/g, " ");
      if (action === "share" || action === "unshare") row.shared = action === "share";
      if (action === "archive" || action === "restore") $("details").close();
      else { showMetadata(row); $("detail-status").textContent = "已保存"; }
    }
    await refresh();
  } catch (error) { if (selected === row) $("detail-status").textContent = error.message; }
  finally { for (const button of controls) button.disabled = false; }
}
$("rename-form").onsubmit = event => { event.preventDefault(); change("rename", $("new-name").value); };
$("sharing").onclick = () => {
  if (selected.shared || confirm("共享后，所有已配对账号都可以搜索并下载这条路线。继续共享？"))
    change(selected.shared ? "unshare" : "share");
};
$("archive").onclick = () => {
  if (selected.archived || confirm("归档后手机将无法从库中找到这条记录。可以在「已归档」中恢复。"))
    change(selected.archived ? "restore" : "archive");
};
$("download").onclick = async () => {
  const row = selected;
  try {
    const blob = await (await request(api + "/" + row.id + "/gpx")).blob();
    if (selected !== row) return;
    const anchor = document.createElement("a"), url = URL.createObjectURL(blob);
    anchor.href = url; anchor.download = row.name + ".gpx"; anchor.click();
    setTimeout(() => URL.revokeObjectURL(url), 30000);
  } catch (error) { if (selected === row) $("detail-status").textContent = error.message; }
};
