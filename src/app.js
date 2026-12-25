import { Room, RoomEvent, Track, ExternalE2EEKeyProvider, createLocalAudioTrack } from 'livekit-client';

const $ = (id) => document.getElementById(id);
const OPEN_DB = 42, HANG_MS = 800, MAX_TX_MS = 60000;
let room, mic, meterTrack, ctx, timer, wakeLock;
let byButton = false;
let lo = 0, hi = 0;
let talking = false, quietSince = 0, txStarted = 0, locked = false;

const busyBy = () => [...room.remoteParticipants.values()].find((p) => p.isMicrophoneEnabled);

function show() {
  if (!room) return;
  const other = busyBy();
  const s = $('status');
  if (talking) { s.textContent = 'LÄHETYS'; s.className = 'tx'; }
  else if (other) { s.textContent = 'PUHUU: ' + (other.name || other.identity); s.className = 'rx'; }
  else { s.textContent = 'VAPAA'; s.className = ''; }
  $('members').textContent = 'Kanavalla: ' + (room.remoteParticipants.size + 1);
}

function beep(freq) {
  const o = ctx.createOscillator(), g = ctx.createGain();
  o.frequency.value = freq; g.gain.value = 0.15;
  o.connect(g).connect(ctx.destination);
  o.start(); o.stop(ctx.currentTime + 0.08);
}

async function setTalking(on) {
  if (!mic || on === talking) return;
  if (on && (busyBy() || room.state !== 'connected')) { beep(220); return; }
  talking = on;
  if (on) { lo = 999; hi = 0; }
  else $('last').textContent = 'Viime lähetys ' + ((Date.now() - txStarted) / 1000).toFixed(1) + ' s, mikki ' + Math.min(lo, hi) + '–' + hi + ' dB';
  txStarted = Date.now();
  show();
  await (talking ? mic.unmute() : mic.mute());
}

// Mikin taso samalla asteikolla kuin Android-testiapissa.
const MIC_OPTS = { echoCancellation: false, noiseSuppression: false, autoGainControl: false };
const HEADSET = /wired|headset(?! earpiece)|kuuloke|usb/i;

// Android-selain valitsee usein puhelimen oman mikin: vaihdetaan kuulokemikkiin, jos sellainen näkyy.
async function openMic(wanted) {
  let track = await createLocalAudioTrack(wanted ? { ...MIC_OPTS, deviceId: { exact: wanted } } : MIC_OPTS);
  const inputs = (await navigator.mediaDevices.enumerateDevices()).filter((d) => d.kind === 'audioinput');
  const current = track.mediaStreamTrack.getSettings().deviceId;
  const headset = !wanted && inputs.find((d) => HEADSET.test(d.label) && !/bluetooth/i.test(d.label));
  if (headset && headset.deviceId !== current) {
    track.stop();
    track = await createLocalAudioTrack({ ...MIC_OPTS, deviceId: { exact: headset.deviceId } });
  }
  const used = track.mediaStreamTrack.getSettings().deviceId;
  $('mic').replaceChildren(...inputs.map((d, i) => new Option(d.label || 'Mikrofoni ' + (i + 1), d.deviceId, false, d.deviceId === used)));
  return track;
}

async function changeMic() {
  if (!room || !mic) return;
  await setTalking(false);
  clearInterval(timer);
  meterTrack.stop();
  await room.localParticipant.unpublishTrack(mic, true);
  try { mic = await openMic($('mic').value); }
  catch (err) { $('error').textContent = 'Mikrofoni: ' + err.message; mic = await openMic(); }
  meterTrack = mic.mediaStreamTrack.clone();
  await mic.mute();
  await room.localParticipant.publishTrack(mic, { source: Track.Source.Microphone });
  startMeter();
}

function startMeter() {
  const an = ctx.createAnalyser();
  an.fftSize = 2048;
  ctx.createMediaStreamSource(new MediaStream([meterTrack])).connect(an);
  const buf = new Float32Array(an.fftSize);
  timer = setInterval(() => {
    an.getFloatTimeDomainData(buf);
    const rms = Math.sqrt(buf.reduce((a, v) => a + v * v, 0) / buf.length);
    const db = Math.max(0, Math.round(20 * Math.log10(rms * 32768 + 1)));
    $('level').textContent = 'Mikki ' + db + ' dB';
    const now = Date.now();
    if (talking && now - txStarted > MAX_TX_MS) { locked = true; setTalking(false); beep(220); }
    if (talking) { lo = Math.min(lo, db); hi = Math.max(hi, db); }
    if (!$('external').checked) return;
    const open = Number($('threshold').value) || OPEN_DB;
    if (db >= open) { quietSince = 0; if (!talking && !locked && !busyBy()) setTalking(true); }
    else if (db < (Number($('close').value) || 0)) {
      quietSince ||= now;
      if (now - quietSince >= HANG_MS) { locked = false; if (talking && !byButton) setTalking(false); }
    }
  }, 50);
}

// JWT:ssä ei ole välejä eikä rivinvaihtoja; kopiointi voi lisätä niitä.
function cleanToken(raw) {
  const t = raw.replace(/[\s\u00ad\u200b\u2010\u2011]/g, '');
  const parts = t.split('.');
  let data;
  try { data = JSON.parse(atob(parts[1].replace(/-/g, '+').replace(/_/g, '/'))); } catch {}
  if (parts.length !== 3 || !data || parts[2].length !== 43) throw new Error('Token on vajaa tai muuttunut kopioinnissa. Kopioi se uudelleen kokonaan.');
  if (data.exp * 1000 < Date.now()) throw new Error('Token on vanhentunut. Luo uusi.');
  return t;
}

async function join(e) {
  e.preventDefault();
  $('error').textContent = '';
  $('connect').disabled = true;
  let step = 'Aloitus';
  try {
    const url = $('url').value.trim(), token = cleanToken($('token').value), pass = $('pass').value;
    if (pass.length < 12) throw new Error('Salauslauseessa pitää olla vähintään 12 merkkiä.');
    ctx = new AudioContext();
    await ctx.resume();
    step = 'Mikrofoni';
    mic = await openMic();
    step = 'Yhdistäminen';
    const keyProvider = new ExternalE2EEKeyProvider();
    await keyProvider.setKey(pass);
    room = new Room({ e2ee: { keyProvider, worker: new Worker('e2ee.worker.js') } });
    await room.setE2EEEnabled(true);
    room
      .on(RoomEvent.TrackSubscribed, (t) => { if (t.kind === Track.Kind.Audio) document.body.append(t.attach()); show(); })
      .on(RoomEvent.TrackUnsubscribed, (t) => { t.detach().forEach((el) => el.remove()); show(); })
      .on(RoomEvent.TrackMuted, show)
      .on(RoomEvent.TrackUnmuted, (pub, p) => { if (!p.isLocal) beep(880); show(); })
      .on(RoomEvent.ParticipantConnected, show)
      .on(RoomEvent.ParticipantDisconnected, show)
      .on(RoomEvent.EncryptionError, () => { $('error').textContent = 'Salausvirhe: tarkista, että salauslause on kaikilla sama.'; })
      .on(RoomEvent.Reconnecting, () => { $('status').textContent = 'YHDISTETÄÄN…'; })
      .on(RoomEvent.Reconnected, show)
      .on(RoomEvent.AudioPlaybackStatusChanged, () => { $('sound').hidden = !room || room.canPlaybackAudio; })
      .on(RoomEvent.Disconnected, leave);
    await room.connect(url, token);
    meterTrack = mic.mediaStreamTrack.clone();
    await mic.mute(); // mykistys ennen julkaisua: mitään ei lähde ilman PTT:tä
    await room.localParticipant.publishTrack(mic, { source: Track.Source.Microphone });
    // Äänen toiston esto ei saa kaataa liittymistä: näytetään nappi.
    try { await room.startAudio(); } catch {}
    $('sound').hidden = room.canPlaybackAudio;
    startMeter();
    $('join').hidden = true;
    $('radio').hidden = false;
    try { wakeLock = await navigator.wakeLock?.request('screen'); } catch {}
    show();
  } catch (err) {
    leave();
    $('error').textContent = err.name === 'NotAllowedError'
      ? step + ': selain esti käytön. Salli mikrofoni sivulle selaimen asetuksista ja yritä uudelleen.'
      : step + ': ' + err.message;
  }
}

function leave() {
  clearInterval(timer);
  talking = false; locked = false;
  const r = room, m = mic;
  room = mic = null;
  m?.stop(); meterTrack?.stop(); r?.disconnect(); ctx?.close(); wakeLock?.release();
  ctx = meterTrack = wakeLock = null;
  $('join').hidden = false;
  $('radio').hidden = true;
  $('connect').disabled = false;
}

$('join').addEventListener('submit', join);
$('leave').addEventListener('click', leave);
$('mic').addEventListener('change', changeMic);
$('sound').addEventListener('click', async () => { await room?.startAudio(); ctx?.resume(); });
const ptt = $('ptt');
ptt.addEventListener('pointerdown', (e) => { ptt.setPointerCapture(e.pointerId); byButton = true; setTalking(true); });
for (const ev of ['pointerup', 'pointercancel', 'lostpointercapture']) ptt.addEventListener(ev, () => { byButton = false; locked = false; setTalking(false); });
ptt.addEventListener('contextmenu', (e) => e.preventDefault());
document.addEventListener('visibilitychange', () => { if (document.hidden) setTalking(false); });

// Osoite ja avain voi antaa linkin #-osassa, joka ei lähde sivupalvelimelle.
const q = new URLSearchParams(location.hash.slice(1));
for (const id of ['url', 'token']) if (q.get(id)) $(id).value = q.get(id);
history.replaceState(null, '', location.pathname);
