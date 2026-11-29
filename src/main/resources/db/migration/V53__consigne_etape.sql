-- Écran Exploitation (#274) : consigne d'exploitation et geste conseillé d'une étape, saisis dans la conception et affichés
-- sur l'incident de l'étape. Nuls = aucune consigne, geste par défaut de l'écran.
ALTER TABLE chain_step ADD COLUMN consigne VARCHAR(2000);
ALTER TABLE chain_step ADD COLUMN action_conseillee VARCHAR(16);
