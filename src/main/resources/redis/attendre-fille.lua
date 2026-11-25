-- Inscrit un run SUB_CHAIN parmi les attendants d'une fille. Si la fille est déjà close, elle est ajoutée aux filles à
-- conclure (rien ne se perd si l'appelant s'arrête) et le script le dit. Une fille ABSENTE (terminée puis archivée et purgée
-- avant l'inscription : course sous forte charge) compte comme close : son statut se lit alors dans l'archive.
-- KEYS[1] = attendants de la fille, KEYS[2] = hash de la fille, KEYS[3] = filles à conclure
-- ARGV[1] = attendant (<production>:<run>:<tentative>), ARGV[2] = id de la fille
-- Retour : 1 si la fille est déjà close, 0 sinon.
redis.call('SADD', KEYS[1], ARGV[1])
local statut = redis.call('HGET', KEYS[2], 'statut')
if (not statut) or (statut ~= 'PENDING' and statut ~= 'RUNNING') then
  redis.call('SADD', KEYS[3], ARGV[2])
  return 1
end
return 0
