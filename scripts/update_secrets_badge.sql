-- Script PostgreSQL pour marquer comme "vus" (claim) les secrets (rang 2 et 3)
-- afin de supprimer le badge rouge pour les utilisateurs qui ne les ont pas cliqués.

-- Pour le niveau 2
INSERT INTO user_claimed_secret_rewards (user_id, secret_level_key)
SELECT u.user_id, CONCAT(u.secret_name, ':2')
FROM user_unlocked_secrets u
WHERE u.level >= 2
  AND NOT EXISTS (
      SELECT 1 FROM user_claimed_secret_rewards c
      WHERE c.user_id = u.user_id AND c.secret_level_key = CONCAT(u.secret_name, ':2')
  );

-- Pour le niveau 3 (si applicable)
INSERT INTO user_claimed_secret_rewards (user_id, secret_level_key)
SELECT u.user_id, CONCAT(u.secret_name, ':3')
FROM user_unlocked_secrets u
WHERE u.level >= 3
  AND NOT EXISTS (
      SELECT 1 FROM user_claimed_secret_rewards c
      WHERE c.user_id = u.user_id AND c.secret_level_key = CONCAT(u.secret_name, ':3')
  );
