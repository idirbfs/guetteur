-- Rend un verrou court, seulement s'il est détenu par l'appelant.
-- KEYS[1] = clé du verrou ; ARGV[1] = détenteur
-- Retour : 1 si rendu, 0 sinon.
if redis.call('GET', KEYS[1]) == ARGV[1] then
  redis.call('DEL', KEYS[1])
  return 1
end
return 0
