-- Crée une production et ses runs (tous les statuts passés par l'appelant), les inscrit parmi les actives.
-- Unicité (chaîne, date, occurrence) par SET NX, atomique avec la création : retour 0 sans rien écrire si la clé existe.
-- KEYS[1] = clé d'unicité, KEYS[2] = hash prod, KEYS[3] = set des runs, KEYS[4] = zset actives,
-- KEYS[5..] = hash des runs (même ordre que ARGV)
-- ARGV[1] = score (date prévue, ms), ARGV[2] = id de production, ARGV[3] = nombre de champs de la production (paires),
-- puis les paires champ/valeur de la production, puis pour chaque run : id, nombre de paires, paires.
if not redis.call('SET', KEYS[1], ARGV[2], 'NX') then
  return 0
end
local i = 4
local n = tonumber(ARGV[3])
for _ = 1, n do
  redis.call('HSET', KEYS[2], ARGV[i], ARGV[i + 1])
  i = i + 2
end
local k = 5
while i <= #ARGV do
  local runId = ARGV[i]
  local m = tonumber(ARGV[i + 1])
  i = i + 2
  for _ = 1, m do
    redis.call('HSET', KEYS[k], ARGV[i], ARGV[i + 1])
    i = i + 2
  end
  redis.call('SADD', KEYS[3], runId)
  k = k + 1
end
redis.call('ZADD', KEYS[4], ARGV[1], ARGV[2])
return 1
