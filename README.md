# Vox Website

Vox for Android landing page with a drag-to-tilt phone preview, release updates,
a bug report form, and a private admin inbox. The interactive phone demonstrates
the interface using sample tracks. Its controls simulate playback.

## Run it on Windows

Use Node.js 22.9 or newer. Node.js 24 LTS works with this project.

1. Extract these files into your existing `Vox Website` or `Vox Music` folder.
   The project's `package.json` and `package-lock.json` replace the ones from
   `npm init`. Keep them alongside `server.js`.
2. In CMD, run `npm install` and `copy .env.example .env`.
3. Run `npm run dev` and open <http://localhost:3000>. The landing page and
   interactive preview run before the database is configured.
4. For the database, put the Aiven CA certificate `ca.pem` beside `server.js`.
   Open `.env` in VS Code and set `MYSQL_HOST` to the Host from the Aiven
   Overview page. Use the port from the Port row and set `MYSQL_PASSWORD` to
   the password for `vox_web`. The template uses `defaultdb` from Workbench.
5. Generate a private admin token in CMD with:

   ```cmd
   node -p "require('node:crypto').randomBytes(32).toString('hex')"
   ```

   Copy the output into `VOX_ADMIN_TOKEN` in `.env`. Use it to sign in
   at <http://localhost:3000/admin>.

6. Run `npm run check:db` in another CMD window in the project folder. Restart
   `npm run dev` after changing `.env`. Test by sending one report and
   checking it in the admin inbox. To publish an announcement, select
   **Show on the website** before saving.

The project expects the existing `bug_reports` and `announcements` tables.
Use `vox_web` with the following MySQL permissions:

- `bug_reports` — SELECT, INSERT, and UPDATE on the status column.
- `announcements` — SELECT, INSERT, and UPDATE on title, body, category and
  published_at.

Keep the database password and admin token in server environment variables.
The admin token stays in the browser's memory for the current page session.
Reports and their optional contact emails are available only through the admin API.

## Later on Vercel

Import this project as an Express app. Use the same database settings in your
project's Environment Variables. Set `MYSQL_CA_PEM` to the full contents of
`ca.pem` including the BEGIN and END lines. The deployed service must be able
to reach Aiven. The local report rate limiter is per running instance. For a
public deployment, configure a deployment-level rate limit on `POST /api/reports`.

The Android download is disabled by default. Set `VOX_RELEASES_ENABLED=true`
after the latest public release in `kinozxcc0/Vox` includes the signed
`Vox.apk` and `Vox-source.zip` as assets of the same public GitHub Release.
Upload a source archive with the exact Android and Rust source, build scripts,
and license notices used for the APK. The download button redirects to the APK
from that release. What’s New shows the download count for that APK asset
and links the matching source and release notes.

## Files

```text
Vox Website/
  views/             Landing page and admin HTML
  public/            CSS, browser JavaScript and artwork
  src/               MySQL connection and GitHub Releases integration
  scripts/           Local database check
  server.js          Express routes
  .env.example       Local environment settings template
  package.json
  package-lock.json
```

Vox is an Android adaptation of [ytm-rs](https://github.com/grapedjuice/ytm-rs)
by grapedjuice and contributors. The site links to the upstream project,
[license](https://github.com/grapedjuice/ytm-rs/blob/main/LICENSE) and
[Discord](https://discord.gg/wj9ycNgHV6).
