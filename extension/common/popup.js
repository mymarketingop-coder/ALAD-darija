const TEXT = {
  fr: {
    limit: 'Limite de tokens par jour', save: 'Enregistrer la clé', change: 'Changer la clé', key: 'Clé Gemini (Google AI Studio)',
    lang: 'Langue du doublage', auto: 'Démarrer avec chaque vidéo', bubble: 'Taille du bouton flottant', sync: 'Retarder la voix originale (synchro)', nokey: 'Enregistrez d’abord votre clé.', getKey: 'Obtenir une clé API Gemini ↗', dub: 'Volume du doublage', original: 'Volume original', start: 'Démarrer', stop: 'Arrêter',
    left: (u, l) => `${u} utilisés · environ ${l} restants (estimation)`, exhausted: 'Quota du jour épuisé',
    connecting: 'Connexion…', ready: 'Doublage en cours', reconnecting: 'Reconnexion…', stopped: '',
    novideo: 'Aucune vidéo en lecture trouvée. Lancez la vidéo puis réessayez.',
    protected: 'Ce lecteur ne permet pas de capter le son dans ce navigateur.',
    click: 'Cliquez une fois sur la page, puis réessayez.', error: 'Erreur : '
  },
  ar: {
    limit: 'حدّ التوكن في اليوم', save: 'حفظ المفتاح', change: 'تغيير المفتاح', key: 'مفتاح Gemini (من Google AI Studio)',
    lang: 'لغة الدبلجة', auto: 'ابدأ مع كل فيديو', bubble: 'حجم الزر العائم', sync: 'تأخير الصوت الأصلي (مزامنة)', nokey: 'احفظ المفتاح أولًا.', getKey: 'احصل على مفتاح Gemini ↗', dub: 'صوت الدبلجة', original: 'الصوت الأصلي', start: 'ابدأ', stop: 'أوقف',
    left: (u, l) => `المستعمل ${u} · الباقي تقريبًا ${l} (تقدير)`, exhausted: 'انتهت حصة اليوم',
    connecting: 'جارٍ الاتصال…', ready: 'الدبلجة تعمل', reconnecting: 'إعادة الاتصال…', stopped: '',
    novideo: 'لا يوجد فيديو قيد التشغيل. شغّل الفيديو ثم أعد المحاولة.',
    protected: 'هذا المشغّل لا يسمح بالتقاط الصوت في هذا المتصفح.',
    click: 'انقر مرة على الصفحة ثم أعد المحاولة.', error: 'خطأ: '
  }
};
const $ = (id) => document.getElementById(id);
let changing = false;

async function draw() {
  const s = await load();
  const t = TEXT[s.ui];
  document.documentElement.dir = s.ui === 'ar' ? 'rtl' : 'ltr';
  document.querySelectorAll('[data-t]').forEach((el) => (el.textContent = t[el.dataset.t]));
  $('keyInput').placeholder = t.key;
  $('keyForm').hidden = !!s.key && !changing;
  $('keyDone').hidden = !$('keyForm').hidden;
  for (const id of ['ui', 'lang', 'limit', 'dub', 'original']) if (document.activeElement !== $(id)) $(id).value = s[id];
  $('mobile').hidden = !api.runtime.getManifest().name.includes('Mobile');
  $('auto').checked = s.auto;
  if (document.activeElement !== $('bubble')) $('bubble').value = s.bubble;
  $('bubbleValue').textContent = s.bubble + ' px';
  $('sync').value = s.sync;
  $('dubValue').textContent = s.dub + ' %';
  $('originalValue').textContent = s.original + ' %';

  const used = s.day === today() ? s.used : 0;
  const spent = s.day === today() && s.exhausted;
  const share = spent ? 1 : Math.min(1, used / s.limit);
  $('percent').textContent = Math.round(share * 100) + ' %';
  $('fill').style.width = share * 100 + '%';
  $('fill').style.background = share < 0.8 ? '#35d6e6' : '#ff6b6b';
  const number = (n) => n.toLocaleString('fr-FR');
  $('left').textContent = spent ? t.exhausted : t.left(number(used), number(Math.max(0, s.limit - used)));

  const running = ['connecting', 'ready', 'reconnecting'].includes(s.status);
  $('toggle').textContent = running ? t.stop : t.start;
  $('toggle').className = running ? 'stop' : '';
  $('toggle').disabled = !running && !s.key;
  $('lang').disabled = running;
  $('status').textContent = s.status.startsWith('error:') ? t.error + s.status.slice(6) : t[s.status] ?? '';
}

for (const id of ['ui', 'lang']) $(id).onchange = () => save({ [id]: $(id).value });
$('limit').onchange = () => save({ limit: Number($('limit').value) });
for (const id of ['dub', 'original']) $(id).oninput = () => save({ [id]: Number($(id).value) });
$('auto').onchange = () => save({ auto: $('auto').checked });
$('bubble').oninput = () => save({ bubble: Number($('bubble').value) });
$('sync').onchange = () => save({ sync: $('sync').value });
$('changeKey').onclick = () => { changing = true; $('keyInput').value = ''; draw(); };
$('saveKey').onclick = async () => {
  const key = $('keyInput').value.trim();
  if (!key) return;
  const old = (await load()).key;
  changing = false;
  // A new key starts from zero
  await save(key === old ? { key } : { key, used: 0, exhausted: false });
  draw();
};
$('toggle').onclick = async () => {
  if ($('toggle').className === 'stop') return api.runtime.sendMessage({ type: 'stop' });
  const [tab] = await api.tabs.query({ active: true, currentWindow: true });
  api.runtime.sendMessage({ type: 'start', tabId: tab.id });
};
api.storage.onChanged.addListener(draw);
api.runtime.sendMessage({ type: 'check' }).catch(() => {});
draw();
