# Guide de Migration : Aiven MySQL → Aiven PostgreSQL Free (App sur Render)

> [!TIP]
> **Spécificités Aiven PostgreSQL Free déjà prises en compte :**
> 1. **Certificat TLS Aiven (`ca.pem`)** : [DatabaseUrlEnvironmentPostProcessor.java](file:///C:/Users/doria/Desktop/Project/grimoire/src/main/java/generation/grimoire/config/DatabaseUrlEnvironmentPostProcessor.java) force automatiquement `sslmode=require` sur `*.aivencloud.com` (même si vous copiez l'URL JDBC `?ssl=true` d'Aiven qui planterait sinon en `PKIX path building failed` sans truststore).
> 2. **Limite de 20 connexions Aiven Free** : [application.properties](file:///C:/Users/doria/Desktop/Project/grimoire/src/main/resources/application.properties#L7-L11) limite HikariCP à `DB_POOL_SIZE=5` connexions max (même lors d'un redéploiement sans coupure sur Render où ancien + nouveau conteneur tournent quelques secondes en parallèle : `5 + 5 = 10 < 17` connexions disponibles).

---

## Procédure le jour J (~10 minutes)

```mermaid
flowchart LR
    A["1. Créer service PostgreSQL Free sur Aiven"] --> B["2. Initialiser le schéma via Hibernate"]
    B --> C["3. Copier données MySQL -> Postgres (migrate_aiven_to_postgres.mjs)"]
    C --> D["4. Remplacer l'URL sur Render"]
    D --> E["5. Vérifier en prod & supprimer Aiven MySQL"]
```

### Étape 1 — Créer la base PostgreSQL Free sur Aiven
1. Dans la console Aiven : **Create service → PostgreSQL → Free plan** (choisir la région AWS/Cloud la plus proche de votre Web Service Render, ex: `eu-central-1` Frankfurt ou `eu-west-3` Paris).
2. Dans **Overview → Connection information**, copier la **Service URI** :
   `postgres://avnadmin:AVNS_xxxxx@pg-xxxxx.a.aivencloud.com:PORT/defaultdb?sslmode=require`

### Étape 2 — Générer le schéma PostgreSQL exact via Hibernate
Depuis votre PC, lancez une fois l'application connectée à la nouvelle base PostgreSQL Aiven vide pour créer toutes les tables :

```powershell
$env:DATABASE_URL="postgres://avnadmin:AVNS_xxxxx@pg-xxxxx.a.aivencloud.com:PORT/defaultdb?sslmode=require"
.\mvnw.cmd spring-boot:run
```
Dès que `Started GrimoireApplication` apparaît dans les logs, coupez avec `Ctrl+C` puis nettoyez la variable : `Remove-Item Env:DATABASE_URL`.

### Étape 3 — Copier toutes les données d'Aiven MySQL vers Aiven PostgreSQL

```powershell
# 1. Installer les drivers Node temporaires (hors package.json)
npm install --no-save mysql2 pg

# 2. Renseigner les 2 Service URIs Aiven (MySQL source et PostgreSQL cible)
$env:MYSQL_URL="mysql://avnadmin:MDP_MYSQL@mysql-xxxxx.a.aivencloud.com:PORT/defaultdb?ssl-mode=REQUIRED"
$env:POSTGRES_URL="postgres://avnadmin:MDP_PG@pg-xxxxx.a.aivencloud.com:PORT/defaultdb?sslmode=require"

# 3. Simulation complète sans écriture (vérifie 100 % des lignes et conversions)
node scripts/migrate_aiven_to_postgres.mjs --dry-run

# 4. Migration réelle (transactionnelle + réalignement des séquences IDENTITY + contrôle des compteurs)
node scripts/migrate_aiven_to_postgres.mjs --execute
```

### Étape 4 — Pousser le code & basculer les variables sur Render
1. Commiter et pousser les modifications du dépôt *(grâce au maintien temporaire de `mysql-connector-j` dans [pom.xml](file:///C:/Users/doria/Desktop/Project/grimoire/pom.xml), pousser avant de changer les variables ne casse rien)*.
2. Dans **Render → votre Web Service → Environment** :
   - **Ajouter** `DATABASE_URL` = `postgres://avnadmin:MDP_PG@pg-xxxxx.a.aivencloud.com:PORT/defaultdb?sslmode=require` *(la Service URI Aiven PostgreSQL telle quelle !)*
   - **Supprimer** les anciennes variables MySQL :
     - `SPRING_DATASOURCE_URL`
     - `SPRING_DATASOURCE_USERNAME`
     - `SPRING_DATASOURCE_PASSWORD`
     - `SPRING_JPA_DATABASE_PLATFORM` *(si présente)*
   *(Si vous utilisez aussi la Lambda AWS `rpg-coldrestart` dans `.github/workflows/deploy.yml`, mettez la même `DATABASE_URL` dans sa configuration).*

### Étape 5 — Vérification finale & nettoyage
1. Vérifier sur l'application en ligne : login, personnages, inventaire, et création d'un objet ou combat.
2. Après 24-48h de stabilité, éteindre/supprimer l'instance Aiven MySQL et retirer le bloc `mysql-connector-j` de [pom.xml](file:///C:/Users/doria/Desktop/Project/grimoire/pom.xml#L53-L59).
