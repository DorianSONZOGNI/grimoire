#!/usr/bin/env node
/**
 * Script de migration des données : Aiven MySQL -> Render PostgreSQL (Grimoire)
 *
 * Prérequis ponctuel :
 *   npm install --no-save mysql2 pg
 *
 * Usage :
 *   # 1) Simulation complète sans écriture (recommandé en premier) :
 *   $env:MYSQL_URL="mysql://avnadmin:PASS@HOST:PORT/defaultdb?ssl-mode=REQUIRED"
 *   $env:POSTGRES_URL="postgresql://USER:PASS@dpg-xxx.frankfurt-postgres.render.com/DBNAME"
 *   node scripts/migrate_aiven_to_postgres.mjs --dry-run
 *
 *   # 2) Exécution réelle (atomique : transaction PostgreSQL complète avec ROLLBACK si erreur) :
 *   node scripts/migrate_aiven_to_postgres.mjs --execute
 */

const modeExecute = process.argv.includes('--execute');

function stripJdbcPrefix(url) {
  return url ? url.trim().replace(/^jdbc:/i, '') : '';
}

function parseMysqlConfig() {
  const raw = stripJdbcPrefix(process.env.MYSQL_URL || '');
  if (!raw) {
    throw new Error('Variable MYSQL_URL manquante. Exemple : mysql://avnadmin:pass@host:port/defaultdb');
  }
  const u = new URL(raw);
  const sslMode = (u.searchParams.get('ssl-mode') || u.searchParams.get('sslMode') || '').toUpperCase();
  const useSsl = sslMode !== 'DISABLED' && sslMode !== 'FALSE' && u.hostname !== 'localhost' && u.hostname !== '127.0.0.1';

  return {
    host: u.hostname,
    port: u.port ? Number(u.port) : 3306,
    user: u.username ? decodeURIComponent(u.username) : process.env.MYSQL_USER,
    password: u.password ? decodeURIComponent(u.password) : process.env.MYSQL_PASSWORD,
    database: u.pathname.replace(/^\//, ''),
    timezone: 'Z', // Conserve les Instant/DATETIME en UTC exact (serverTimezone=UTC)
    dateStrings: false,
    ssl: useSsl ? { rejectUnauthorized: false } : undefined,
  };
}

function parsePostgresConfig() {
  const raw = stripJdbcPrefix(process.env.POSTGRES_URL || '').replace(/^postgres:\/\//i, 'postgresql://');
  if (!raw) {
    throw new Error('Variable POSTGRES_URL manquante. Exemple : postgresql://user:pass@dpg-xxx.frankfurt-postgres.render.com/dbname');
  }
  const u = new URL(raw);
  if (/^dpg-[a-z0-9-]+$/i.test(u.hostname)) {
    throw new Error(
      `Hôte Render interne détecté (${u.hostname}). Depuis votre PC, utilisez l'External Database URL Render (*.postgres.render.com) pour migrer les données.`
    );
  }
  const sslParam = (u.searchParams.get('sslmode') || '').toLowerCase();
  const isLocal = u.hostname === 'localhost' || u.hostname === '127.0.0.1';
  const useSsl = !isLocal && sslParam !== 'disable';

  return {
    host: u.hostname,
    port: u.port ? Number(u.port) : 5432,
    user: u.username ? decodeURIComponent(u.username) : process.env.POSTGRES_USER,
    password: u.password ? decodeURIComponent(u.password) : process.env.POSTGRES_PASSWORD,
    database: u.pathname.replace(/^\//, ''),
    ssl: useSsl ? { rejectUnauthorized: false } : false,
  };
}

function convertValue(val, pgDataType) {
  if (val === null || val === undefined) return null;

  if (pgDataType === 'boolean') {
    if (Buffer.isBuffer(val)) return val.length > 0 && val[0] !== 0;
    if (typeof val === 'boolean') return val;
    if (typeof val === 'number' || typeof val === 'bigint') return Number(val) !== 0;
    const s = String(val).trim().toLowerCase();
    return s === '1' || s === 'true' || s === 't';
  }

  if (pgDataType === 'smallint' || pgDataType === 'integer' || pgDataType === 'bigint') {
    if (Buffer.isBuffer(val)) return val.length > 0 ? val.readUIntBE(0, val.length) : 0;
    return val;
  }

  if (pgDataType === 'character varying' || pgDataType === 'text') {
    if (Buffer.isBuffer(val)) return val.toString('utf8').replace(/\u0000/g, '');
    return String(val).replace(/\u0000/g, '');
  }

  return val;
}

function topoSortTables(tables, fkEdges) {
  const tableSet = new Set(tables);
  const deps = new Map(tables.map((t) => [t, new Set()]));
  const dependents = new Map(tables.map((t) => [t, new Set()]));

  for (const { child, parent } of fkEdges) {
    if (child === parent || !tableSet.has(child) || !tableSet.has(parent)) continue;
    deps.get(child).add(parent);
    dependents.get(parent).add(child);
  }

  const queue = tables.filter((t) => deps.get(t).size === 0).sort();
  const ordered = [];

  while (queue.length > 0) {
    const cur = queue.shift();
    ordered.push(cur);
    for (const next of [...dependents.get(cur)].sort()) {
      deps.get(next).delete(cur);
      if (deps.get(next).size === 0) {
        queue.push(next);
      }
    }
  }

  // Fallback si cycle éventuel
  if (ordered.length < tables.length) {
    const remaining = tables.filter((t) => !ordered.includes(t));
    console.warn('[WARN] Dépendance circulaire détectée sur :', remaining.join(', '));
    ordered.push(...remaining);
  }
  return ordered;
}

function quoteIdent(ident) {
  return `"${String(ident).replace(/"/g, '""')}"`;
}

async function main() {
  let mysql;
  let pg;
  try {
    mysql = await import('mysql2/promise');
    pg = await import('pg');
  } catch {
    console.error('Modules requis absents. Exécutez d\'abord : npm install --no-save mysql2 pg');
    process.exit(1);
  }

  const mysqlCfg = parseMysqlConfig();
  const pgCfg = parsePostgresConfig();

  console.log(`Mode : ${modeExecute ? 'EXECUTION RÉELLE (--execute)' : 'SIMULATION (--dry-run)'}`);
  console.log(`Source MySQL      : ${mysqlCfg.host}:${mysqlCfg.port}/${mysqlCfg.database}`);
  console.log(`Cible PostgreSQL  : ${pgCfg.host}:${pgCfg.port}/${pgCfg.database}\n`);

  const mysqlConn = await mysql.default.createConnection(mysqlCfg);
  const pgClient = new pg.default.Client(pgCfg);
  await pgClient.connect();

  try {
    // 1. Introspection PostgreSQL (schéma créé par Hibernate)
    const pgTablesRes = await pgClient.query(`
      SELECT table_name
      FROM information_schema.tables
      WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
      ORDER BY table_name
    `);
    const pgTables = pgTablesRes.rows.map((r) => r.table_name);

    if (pgTables.length < 15) {
      throw new Error(
        `Seulement ${pgTables.length} table(s) trouvée(s) dans PostgreSQL (schéma public). ` +
        `Démarrez d'abord l'application Spring Boot une fois sur la base PostgreSQL vide (ddl-auto=update) pour que Hibernate génère le schéma exact, puis relancez ce script.`
      );
    }

    const pgColsRes = await pgClient.query(`
      SELECT table_name, column_name, data_type
      FROM information_schema.columns
      WHERE table_schema = 'public'
      ORDER BY table_name, ordinal_position
    `);
    const pgColsByTable = new Map();
    for (const row of pgColsRes.rows) {
      if (!pgColsByTable.has(row.table_name)) pgColsByTable.set(row.table_name, new Map());
      pgColsByTable.get(row.table_name).set(row.column_name.toLowerCase(), {
        pgCol: row.column_name,
        dataType: row.data_type,
      });
    }

    const fkRes = await pgClient.query(`
      SELECT child.relname AS child_table, parent.relname AS parent_table
      FROM pg_constraint c
      JOIN pg_class child ON c.conrelid = child.oid
      JOIN pg_namespace ns ON child.relnamespace = ns.oid
      JOIN pg_class parent ON c.confrelid = parent.oid
      WHERE c.contype = 'f' AND ns.nspname = 'public'
    `);
    const orderedPgTables = topoSortTables(
      pgTables,
      fkRes.rows.map((r) => ({ child: r.child_table, parent: r.parent_table }))
    );

    const pkRes = await pgClient.query(`
      SELECT cls.relname AS table_name,
             array_agg(att.attname::text ORDER BY k.ord) AS pk_cols
      FROM pg_constraint con
      JOIN pg_class cls ON con.conrelid = cls.oid
      JOIN pg_namespace ns ON cls.relnamespace = ns.oid
      JOIN unnest(con.conkey) WITH ORDINALITY AS k(attnum, ord) ON true
      JOIN pg_attribute att ON att.attrelid = cls.oid AND att.attnum = k.attnum
      WHERE con.contype = 'p' AND ns.nspname = 'public'
      GROUP BY cls.relname
    `);
    const pkColsByTable = new Map(pkRes.rows.map((r) => [r.table_name, r.pk_cols]));

    // 2. Introspection MySQL
    const [mysqlTablesRows] = await mysqlConn.query(
      `SELECT TABLE_NAME AS tableName FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE'`
    );
    const mysqlTableByLower = new Map();
    for (const r of mysqlTablesRows) {
      mysqlTableByLower.set(String(r.tableName).toLowerCase(), String(r.tableName));
    }

    for (const [lower, orig] of mysqlTableByLower.entries()) {
      if (!pgTables.some((t) => t.toLowerCase() === lower)) {
        console.warn(`[INFO] Table MySQL ignorée (absente du schéma Hibernate PostgreSQL) : ${orig}`);
      }
    }

    // 3. Transaction PostgreSQL si --execute
    if (modeExecute) {
      await pgClient.query('BEGIN');
      const truncateList = [...orderedPgTables].reverse().map(quoteIdent).join(', ');
      console.log(`Nettoyage initial des tables cibles PostgreSQL (TRUNCATE ... RESTART IDENTITY CASCADE)...`);
      await pgClient.query(`TRUNCATE TABLE ${truncateList} RESTART IDENTITY CASCADE`);
    }

    const summary = [];

    for (const pgTable of orderedPgTables) {
      const mysqlTable = mysqlTableByLower.get(pgTable.toLowerCase());
      if (!mysqlTable) {
        summary.push({ table: pgTable, mysqlRows: 0, migratedRows: 0, note: 'Absente sur MySQL (vide)' });
        continue;
      }

      const [rows] = await mysqlConn.query(`SELECT * FROM \`${mysqlTable.replace(/`/g, '``')}\``);
      const pgColMap = pgColsByTable.get(pgTable);

      if (rows.length === 0) {
        summary.push({ table: pgTable, mysqlRows: 0, migratedRows: 0, note: 'OK (0 ligne)' });
        continue;
      }

      const sampleKeys = Object.keys(rows[0]);
      const mappedCols = [];
      const skippedCols = [];

      for (const mk of sampleKeys) {
        const target = pgColMap.get(mk.toLowerCase());
        if (target) {
          mappedCols.push({ mysqlCol: mk, pgCol: target.pgCol, dataType: target.dataType });
        } else {
          skippedCols.push(mk);
        }
      }

      if (skippedCols.length > 0) {
        console.warn(`[INFO] ${pgTable}: colonnes MySQL obsolètes ignorées : ${skippedCols.join(', ')}`);
      }

      // Conversion et validation mémoire (exécutée même en --dry-run !)
      let finalRows = rows.map((r) =>
        mappedCols.map((c) => convertValue(r[c.mysqlCol], c.dataType))
      );

      // Détection et fusion des doublons éventuels sur la PK PostgreSQL (ex: ElementCollection MySQL sans PK)
      let dupCount = 0;
      const pkCols = pkColsByTable.get(pgTable) || [];
      const pkIndices = pkCols.map((pk) => mappedCols.findIndex((c) => c.pgCol === pk));
      if (pkIndices.length > 0 && pkIndices.every((idx) => idx >= 0)) {
        const valueColIdx = mappedCols.findIndex(
          (c, idx) => !pkIndices.includes(idx) && (c.dataType === 'integer' || c.dataType === 'bigint' || c.dataType === 'smallint')
        );
        const byPk = new Map();
        for (const rowVals of finalRows) {
          const pkKey = JSON.stringify(pkIndices.map((idx) => rowVals[idx]));
          const existing = byPk.get(pkKey);
          if (!existing) {
            byPk.set(pkKey, rowVals);
          } else {
            dupCount++;
            if (valueColIdx >= 0 && Number(rowVals[valueColIdx] ?? 0) > Number(existing[valueColIdx] ?? 0)) {
              byPk.set(pkKey, rowVals);
            }
            console.warn(`[WARN] ${pgTable}: doublon sur PK (${pkCols.join(', ')}) = ${pkKey} (fusionné)`);
          }
        }
        finalRows = [...byPk.values()];
      }

      if (modeExecute && finalRows.length > 0) {
        const colListSql = mappedCols.map((c) => quoteIdent(c.pgCol)).join(', ');
        const maxRowsPerBatch = Math.max(1, Math.min(250, Math.floor(30000 / mappedCols.length)));

        for (let offset = 0; offset < finalRows.length; offset += maxRowsPerBatch) {
          const batch = finalRows.slice(offset, offset + maxRowsPerBatch);
          const params = [];
          const valueClauses = batch.map((rowVals) => {
            const placeholders = rowVals.map((v) => {
              params.push(v);
              return `$${params.length}`;
            });
            return `(${placeholders.join(', ')})`;
          });

          await pgClient.query(
            `INSERT INTO ${quoteIdent(pgTable)} (${colListSql}) VALUES ${valueClauses.join(', ')}`,
            params
          );
        }
      }

      const notes = [];
      if (skippedCols.length) notes.push(`Ignoré: ${skippedCols.join(',')}`);
      if (dupCount > 0) notes.push(`Doublons PK fusionnés: ${dupCount}`);

      summary.push({
        table: pgTable,
        mysqlRows: rows.length,
        migratedRows: finalRows.length,
        note: notes.length ? notes.join(' | ') : 'OK',
      });
    }

    // 4. Réalignement de toutes les séquences IDENTITY / SERIAL PostgreSQL + vérification des compteurs
    if (modeExecute) {
      console.log('\nRéalignement des séquences IDENTITY PostgreSQL...');
      for (const pgTable of orderedPgTables) {
        const pgColMap = pgColsByTable.get(pgTable);
        for (const { pgCol } of pgColMap.values()) {
          const seqRes = await pgClient.query(`SELECT pg_get_serial_sequence($1, $2) AS seq`, [
            `public.${quoteIdent(pgTable)}`,
            pgCol,
          ]);
          const seqName = seqRes.rows[0]?.seq;
          if (seqName) {
            const resetRes = await pgClient.query(
              `SELECT setval($1, COALESCE((SELECT MAX(${quoteIdent(pgCol)}) FROM ${quoteIdent(pgTable)}), 1), (SELECT COUNT(*) > 0 FROM ${quoteIdent(pgTable)})) AS val`,
              [seqName]
            );
            console.log(`  - ${pgTable}.${pgCol} (${seqName}) -> ${resetRes.rows[0].val}`);
          }
        }
      }

      console.log('\nVérification stricte du nombre de lignes...');
      for (const item of summary) {
        if (!mysqlTableByLower.has(item.table.toLowerCase())) continue;
        const countRes = await pgClient.query(`SELECT COUNT(*)::int AS cnt FROM ${quoteIdent(item.table)}`);
        const pgCount = countRes.rows[0].cnt;
        if (pgCount !== item.migratedRows) {
          throw new Error(`Écart de lignes sur ${item.table} : attendu=${item.migratedRows} vs PostgreSQL=${pgCount}`);
        }
      }

      await pgClient.query('COMMIT');
      console.log('\n[SUCCÈS] Transaction PostgreSQL validée (COMMIT) !');
    } else {
      console.log('\n[DRY-RUN OK] Toutes les données Aiven ont été lues et converties sans erreur. Relancez avec --execute pour écrire dans PostgreSQL.');
    }

    console.table(summary);
  } catch (err) {
    if (modeExecute) {
      try {
        await pgClient.query('ROLLBACK');
        console.error('[ROLLBACK] Transaction PostgreSQL annulée proprement suite à une erreur.');
      } catch {}
    }
    console.error('\n[ERREUR MIGRATION] :', err.message);
    process.exitCode = 1;
  } finally {
    await mysqlConn.end().catch(() => {});
    await pgClient.end().catch(() => {});
  }
}

main();
