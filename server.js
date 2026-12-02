import { createHash, timingSafeEqual } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import express from 'express';
import { database } from './src/mysql.js';
import { latestRelease, totalApkDownloads } from './src/releases.js';

const app = express();
const homepage = readFileSync(new URL('./views/index.html', import.meta.url), 'utf8');
const adminPage = readFileSync(new URL('./views/admin.html', import.meta.url), 'utf8');
const publicDir = fileURLToPath(new URL('./public/', import.meta.url));
const statuses = ['new', 'in_progress', 'fixed'];
const categories = ['update', 'known_issue', 'maintenance'];
const recentReports = new Map();
let nextCleanup = 0;

app.disable('x-powered-by');
app.use((_req, res, next) => {
  res.set({
    'Content-Security-Policy': "default-src 'self'; img-src 'self'; style-src 'self'; script-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'",
    'Referrer-Policy': 'strict-origin-when-cross-origin',
    'X-Content-Type-Options': 'nosniff',
  });
  next();
});

app.use('/api', (_req, res, next) => {
  res.set('Cache-Control', 'no-store');
  next();
});
app.use('/api', express.json({ limit: '24kb' }));

function fail(message, status = 400) {
  return Object.assign(new Error(message), { status });
}

function field(body, key, max, required = false) {
  const value = body?.[key];
  if (value == null && !required) return null;
  if (typeof value !== 'string' || value.trim().length > max || (required && !value.trim())) {
    throw fail(`Check the ${key.replaceAll('_', ' ')} field.`);
  }
  return value.trim() || null;
}

function checkAdmin(req, _res, next) {
  const expected = process.env.VOX_ADMIN_TOKEN;
  if (!expected || expected.length < 32) return next(fail('Admin access is not configured.', 503));
  const authorization = req.get('Authorization') || '';
  if (!authorization.startsWith('Bearer ')) return next(fail('Enter your admin token.', 401));

  const hash = (value) => createHash('sha256').update(value).digest();
  if (!timingSafeEqual(hash(authorization.slice(7)), hash(expected))) {
    return next(fail('Invalid admin token.', 401));
  }
  next();
}

function limitReports(req, res, next) {
  const now = Date.now();
  const windowMs = 10 * 60_000;
  if (now >= nextCleanup) {
    for (const [key, value] of recentReports) {
      if (value.expires <= now) recentReports.delete(key);
    }
    nextCleanup = now + 60_000;
  }
  // Vercel overwrites x-vercel-forwarded-for. Direct requests use the socket IP.
  const ip = (process.env.VERCEL && req.get('x-vercel-forwarded-for')) || req.ip;
  const found = recentReports.get(ip);
  const entry = found?.expires > now ? found : { count: 0, expires: now + windowMs };
  if (entry.count >= 5 || (!found && recentReports.size >= 10_000)) {
    res.set('Retry-After', '600');
    return next(fail('Too many reports right now. Try again shortly.', 429));
  }
  entry.count++;
  recentReports.set(ip, entry);
  next();
}

function idFrom(req) {
  const id = req.params.id;
  if (!/^[1-9][0-9]{0,19}$/.test(id) || BigInt(id) > 18446744073709551615n) throw fail('Invalid ID.');
  return id;
}

app.get('/api/release', async (_req, res) => {
  res.json({ release: await latestRelease() });
});
app.get('/api/download-count', async (_req, res) => {
  const total = await totalApkDownloads();
  res.set('Cache-Control', 'public, max-age=60, s-maxage=60');
  res.json({ total });
});
app.get('/download', async (_req, res) => {
  res.set('Cache-Control', 'no-store');
  const release = await latestRelease();
  res.redirect(302, release?.downloadUrl ?? 'https://github.com/kinozxcc0/Vox/releases');
});
app.get('/api/announcements', async (_req, res) => {
  const [entries] = await database().query(`
    SELECT id, title, body, category, published_at
    FROM announcements WHERE published_at <= UTC_TIMESTAMP()
    ORDER BY published_at DESC, id DESC LIMIT 12`);
  res.json({ entries });
});
app.post('/api/reports', limitReports, async (req, res) => {
  const body = req.body;
  const email = field(body, 'contact_email', 254);
  if (email && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) throw fail('Enter a valid email address.');
  const values = [
    field(body, 'title', 150, true), field(body, 'description', 4000, true),
    field(body, 'steps_to_reproduce', 2000), field(body, 'app_version', 32, true),
    field(body, 'device_model', 100, true), field(body, 'android_version', 32, true), email,
  ];
  await database().execute(`
    INSERT INTO bug_reports (title, description, steps_to_reproduce, app_version,
      device_model, android_version, contact_email) VALUES (?, ?, ?, ?, ?, ?, ?)`, values);
  res.status(201).json({ message: 'Report sent to the Vox team.' });
});

app.use('/api/admin', checkAdmin);
app.get('/api/admin/reports', async (req, res) => {
  const { status } = req.query;
  if (status && !statuses.includes(status)) throw fail('Invalid status.');
  const before = req.query.before;
  if (before && (typeof before !== 'string' || !/^[1-9][0-9]{0,19}$/.test(before) ||
    BigInt(before) > 18446744073709551615n)) throw fail('Invalid report cursor.');
  const filters = [];
  const values = [];
  if (status) { filters.push('status = ?'); values.push(status); }
  if (before) { filters.push('id < ?'); values.push(before); }
  const where = filters.length ? `WHERE ${filters.join(' AND ')}` : '';
  const [entries] = await database().execute(`
    SELECT id, title, description, steps_to_reproduce, app_version, device_model,
      android_version, contact_email, status, created_at
    FROM bug_reports ${where} ORDER BY id DESC LIMIT 51`, values);
  const more = entries.length > 50;
  if (more) entries.pop();
  res.json({ entries, before: more ? String(entries.at(-1).id) : null });
});
app.patch('/api/admin/reports/:id', async (req, res) => {
  const { status } = req.body || {};
  if (!statuses.includes(status)) throw fail('Invalid status.');
  const [result] = await database().execute('UPDATE bug_reports SET status = ? WHERE id = ?', [status, idFrom(req)]);
  if (!result.affectedRows) throw fail('Report not found.', 404);
  res.json({ status });
});
app.get('/api/admin/announcements', async (_req, res) => {
  const [entries] = await database().query(`
    SELECT id, title, body, category, published_at FROM announcements ORDER BY id DESC LIMIT 100`);
  res.json({ entries });
});

function announcementFields(body) {
  const category = field(body, 'category', 20, true);
  if (!categories.includes(category) || typeof body?.published !== 'boolean') throw fail('Check category and publication status.');
  return [field(body, 'title', 150, true), field(body, 'body', 4000, true), category, body.published];
}
app.post('/api/admin/announcements', async (req, res) => {
  await database().execute(`
    INSERT INTO announcements (title, body, category, published_at)
    VALUES (?, ?, ?, IF(?, UTC_TIMESTAMP(), NULL))`, announcementFields(req.body));
  res.status(201).json({ message: 'Announcement saved.' });
});
app.put('/api/admin/announcements/:id', async (req, res) => {
  const [result] = await database().execute(`
    UPDATE announcements SET title = ?, body = ?, category = ?,
      published_at = IF(?, COALESCE(published_at, UTC_TIMESTAMP()), NULL)
    WHERE id = ?`, [...announcementFields(req.body), idFrom(req)]);
  if (!result.affectedRows) throw fail('Announcement not found.', 404);
  res.json({ message: 'Announcement saved.' });
});

app.get('/', (_req, res) => res.type('html').send(homepage));
app.get('/admin', (_req, res) => {
  res.set({ 'Cache-Control': 'no-store', 'X-Robots-Tag': 'noindex' });
  res.type('html').send(adminPage);
});
app.use('/api', (_req, _res, next) => next(fail('API route not found.', 404)));
app.use(express.static(publicDir));

app.use((error, req, res, _next) => {
  const status = error.status >= 400 && error.status < 600 ? error.status : 503;
  if (status >= 500) console.error('Vox request failed:', req.method, req.path, error.code || error.message);
  const message = status === 413 ? 'The request is too large.'
    : error.type === 'entity.parse.failed' ? 'The request contains invalid JSON.'
      : status >= 500 ? 'This feature is unavailable right now.' : error.message;
  res.status(status).json({ message });
});

if (!process.env.VERCEL) {
  const { values } = parseArgs({
    options: { host: { type: 'string' }, port: { type: 'string' }, strictPort: { type: 'boolean' } },
  });
  const host = values.host || '127.0.0.1';
  const port = Number(values.port || process.env.PORT || 3000);
  app.listen(port, host, () => console.log(`Local: http://${host}:${port}`));
}
export default app;
