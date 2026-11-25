-- Lecture de plusieurs hashes en un appel (lecture seule, aucun effet) : un HGETALL par clé, dans l'ordre des clés.
-- KEYS = clés des hashes (hash tag de leur production ; topologie à un seul Redis)
-- Retour : pour chaque clé, la liste à plat champ/valeur (vide si la clé n'existe pas)
local res = {}
for i = 1, #KEYS do
  res[i] = redis.call('HGETALL', KEYS[i])
end
return res
