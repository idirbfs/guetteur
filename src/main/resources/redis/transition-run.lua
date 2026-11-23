-- CAS d'un run : statut attendu -> cible, champs écrits, événement ajouté au flux dans le même script.
-- KEYS[1] = hash du run, KEYS[2] = flux des événements
-- ARGV[1] = statut attendu, ARGV[2] = statut cible, ARGV[3] = id de production, ARGV[4] = id du run,
-- puis les paires champ/valeur à écrire.
-- Retour : -1 run absent, 0 CAS perdu, 1 transition faite.
if redis.call('EXISTS', KEYS[1]) == 0 then
  return -1
end
if redis.call('HGET', KEYS[1], 'statut') ~= ARGV[1] then
  return 0
end
redis.call('HSET', KEYS[1], 'statut', ARGV[2])
for i = 5, #ARGV, 2 do
  redis.call('HSET', KEYS[1], ARGV[i], ARGV[i + 1])
end
redis.call('XADD', KEYS[2], 'MAXLEN', '~', 1000000, '*', 'production', ARGV[3], 'run', ARGV[4], 'statut', ARGV[2])
return 1
