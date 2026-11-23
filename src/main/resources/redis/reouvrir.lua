-- Réouvre une production DONE_KO / ABORTED (nouvelle tentative de l'étape SUB_CHAIN qui l'a créée) : production RUNNING,
-- runs DONE_KO / ABORTED / SKIPPED (hors saut opérateur) remis WAITING (tentative 0, fin, code et détails effacés),
-- erreur d'application effacée, production réinscrite parmi les actives et à évaluer.
-- KEYS[1] = hash de la production, KEYS[2] = set des runs, KEYS[3] = zset des actives, KEYS[4] = zset à évaluer,
-- KEYS[5] = set des actives de la chaîne ; ARGV[1] = id de production
-- Retour : 1 si rouverte, 0 sinon.
local statut = redis.call('HGET', KEYS[1], 'statut')
if statut ~= 'DONE_KO' and statut ~= 'ABORTED' then
  return 0
end
for _, id in ipairs(redis.call('SMEMBERS', KEYS[2])) do
  local cle = 'app0000:{p' .. ARGV[1] .. '}:run:' .. id
  local st = redis.call('HGET', cle, 'statut')
  if (st == 'DONE_KO' or st == 'ABORTED' or st == 'SKIPPED') and redis.call('HGET', cle, 'saute') ~= '1' then
    redis.call('HSET', cle, 'statut', 'WAITING', 'tentative', '0', 'fin', '', 'code', '', 'details', '')
    redis.call('HDEL', cle, 'jeton', 'prochainEssai')
  end
end
redis.call('HSET', KEYS[1], 'statut', 'RUNNING', 'fin', '')
redis.call('HDEL', KEYS[1], 'enErreur', 'messageErreur')
redis.call('SADD', KEYS[5], ARGV[1])
redis.call('ZADD', KEYS[3], 0, ARGV[1])
redis.call('ZADD', KEYS[4], 0, ARGV[1])
return 1
