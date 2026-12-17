-- =============================================================================
-- Nettoyage BDD PostgreSQL - COLONNES DÉPRÉCIÉES (Session 2)
-- Colonnes validées suite à l'audit du code mort & mécaniques dépréciées.
-- Compatible PostgreSQL (IF EXISTS évite toute erreur si déjà supprimées).
-- =============================================================================

-- 1. Salle : champs autel non persistés (gérés en mémoire via @Transient)
ALTER TABLE salle
  DROP COLUMN IF EXISTS altar_required_spirituality,
  DROP COLUMN IF EXISTS altar_reward_type,
  DROP COLUMN IF EXISTS altar_reward_value;

-- 2. Spell : ancien système de variantes obsolète (remplacé par required_choice_key sur les effets)
ALTER TABLE spell
  DROP COLUMN IF EXISTS variant_id,
  DROP COLUMN IF EXISTS condition_type,
  DROP COLUMN IF EXISTS choice_key;

-- 3. SpellEffect : ancien compteur de charges consumable (mécanique supprimée)
ALTER TABLE spell_effect
  DROP COLUMN IF EXISTS remaining_applications;

-- 4. VoiePassiveEffect : ancien bonus_level orphelin et stat_affected inutilisé
ALTER TABLE voie_passive_effect
  DROP COLUMN IF EXISTS bonus_level,
  DROP COLUMN IF EXISTS stat_affected;

-- 5. SpiritualitePassiveEffect : stat_affected inutilisé
ALTER TABLE spiritualite_passive_effect
  DROP COLUMN IF EXISTS stat_affected;
