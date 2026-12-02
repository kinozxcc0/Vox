const repository = 'kinozxcc0/Vox';
let cached = { until: 0, release: null };

export async function latestRelease() {
  if (process.env.VOX_RELEASES_ENABLED !== 'true') return null;
  if (cached.until > Date.now()) return cached.release;

  const response = await fetch(`https://api.github.com/repos/${repository}/releases/latest`, {
    headers: { Accept: 'application/vnd.github+json', 'User-Agent': 'Vox-Website' },
    signal: AbortSignal.timeout(4000),
  });
  if (response.status === 404) {
    cached = { until: Date.now() + 60_000, release: null };
    return null;
  }
  if (!response.ok) throw new Error('GitHub Releases is unavailable.');

  const data = await response.json();
  const apk = data.assets?.find((asset) => asset.name === 'Vox.apk' && asset.state === 'uploaded');
  const source = data.assets?.find((asset) => asset.name === 'Vox-source.zip' && asset.state === 'uploaded');
  const tag = encodeURIComponent(data.tag_name);
  const release = apk && source ? {
    version: data.tag_name,
    downloadCount: Number.isSafeInteger(apk.download_count) && apk.download_count >= 0 ? apk.download_count : null,
    date: data.published_at,
    notes: String(data.body || '').slice(0, 5000),
    notesUrl: `https://github.com/${repository}/releases/tag/${tag}`,
    downloadUrl: `https://github.com/${repository}/releases/download/${tag}/Vox.apk`,
    sourceUrl: `https://github.com/${repository}/releases/download/${tag}/Vox-source.zip`,
  } : null;
  cached = { until: Date.now() + 300_000, release };
  return release;
}

let downloadTotal;
let downloadTotalExpires = 0;
let downloadTotalPending;

async function fetchApkDownloads() {
  let total = 0;
  let page = 1;
  const signal = AbortSignal.timeout(4000);
  while (true) {
    const response = await fetch(`https://api.github.com/repos/${repository}/releases?per_page=100&page=${page}`, {
      headers: { Accept: 'application/vnd.github+json', 'User-Agent': 'Vox-Website' },
      signal,
    });
    if (!response.ok) throw new Error('GitHub download counts are unavailable.');
    const releases = await response.json();
    for (const release of releases) {
      if (release.draft) continue;
      for (const asset of release.assets ?? []) {
        if (asset.name === 'Vox.apk' && asset.state === 'uploaded' &&
            Number.isSafeInteger(asset.download_count) && asset.download_count >= 0) {
          total += asset.download_count;
        }
      }
    }
    if (releases.length < 100) return total;
    page++;
  }
}

export async function totalApkDownloads() {
  const mediaFireDownloads = 51;
  if (Date.now() < downloadTotalExpires) return mediaFireDownloads + downloadTotal;
  downloadTotalPending ??= fetchApkDownloads().then((total) => {
    downloadTotal = total;
    downloadTotalExpires = Date.now() + 300_000;
    return total;
  }).catch((error) => {
    if (downloadTotal === undefined) throw error;
    downloadTotalExpires = Date.now() + 60_000;
    return downloadTotal;
  }).finally(() => { downloadTotalPending = undefined; });
  return mediaFireDownloads + await downloadTotalPending;
}
