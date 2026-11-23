-- Crée une production et ses runs (tous les statuts passés par l'appelant), les inscrit parmi les actives.
-- Unicité (chaîne, date, occurrence) par SET NX, atomique avec la création : si la clé existe, rien n'est écrit et
-- le script renvoie l'id de la production existante (valeur de la clé) ; sinon il renvoie l'id créé.
-- Écrit aussi la dernière occurrence (clé globale, maximum) et l'ensemble des productions actives de la chaîne
-- (topologie répliquée, pas Cluster : un script peut toucher des clés hors du hash tag de la production).
-- KEYS[1] = clé d'unicité, KEYS[2] = hash prod, KEYS[3] = set des runs, KEYS[4] = zset actives,
-- KEYS[5] = dernière occurrence (chaîne, date), KEYS[6] = set des productions actives de la chaîne,
-- KEYS[7] = zset des productions à évaluer (score = date prévue, ms ; 0 si non anticipée),
-- KEYS[8..] = hash des runs (même ordre que ARGV)
-- ARGV[1] = score (date prévue, ms ; 0 si la production n'est pas anticipée), ARGV[2] = id de production, ARGV[3] = occurrence,
-- ARGV[4] = nombre de champs de la production (paires),
-- puis les paires champ/valeur de la production, puis pour chaque run : id, nombre de paires, paires.
if not redis.call('SET', KEYS[1], ARGV[2], 'NX') then
  return tonumber(redis.call('GET', KEYS[1]))
end
local i = 5
local n = tonumber(ARGV[4])
for _ = 1, n do
  redis.call('HSET', KEYS[2], ARGV[i], ARGV[i + 1])
  i = i + 2
end
local k = 8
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
local occ = tonumber(ARGV[3])
local derniere = redis.call('GET', KEYS[5])
if (not derniere) or tonumber(derniere) < occ then
  redis.call('SET', KEYS[5], ARGV[3])
end
redis.call('SADD', KEYS[6], ARGV[2])
redis.call('ZADD', KEYS[7], ARGV[1], ARGV[2])
return tonumber(ARGV[2])
