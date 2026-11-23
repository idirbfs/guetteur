-- Annule des remises non acquittées : chaque run encore RUNNING sous le lancement demandé repasse PENDING (tentative - 1,
-- lancement et agent effacés) et retourne dans la file de son agent à son rang d'origine.
-- KEYS[1] = flux, KEYS[2] = file de l'agent, KEYS[3] = ensemble des runs en cours de l'agent, KEYS[4] = hash run -> production
-- ARGV[1] = id agent, puis des triplets production, run, lancementId.
-- Retour : nombre de runs remis en file.
local remis = 0
for i = 2, #ARGV, 3 do
  local prod, run, lid = ARGV[i], ARGV[i + 1], ARGV[i + 2]
  local h = 'app0000:{p' .. prod .. '}:run:' .. run
  if redis.call('HGET', h, 'statut') == 'RUNNING' and redis.call('HGET', h, 'lancementId') == lid then
    local tentative = tonumber(redis.call('HGET', h, 'tentative') or '1') - 1
    if tentative < 0 then
      tentative = 0
    end
    redis.call('HSET', h, 'statut', 'PENDING', 'tentative', tentative, 'debut', '')
    redis.call('HDEL', h, 'lancementId', 'agent', 'remisLe', 'recuLe')
    redis.call('DEL', 'app0000:lancement:' .. lid)
    redis.call('SREM', KEYS[3], prod .. ':' .. run)
    redis.call('HDEL', KEYS[4], run)
    redis.call('ZADD', KEYS[2], redis.call('HGET', h, 'scorePret') or '0', prod .. ':' .. run)
    redis.call('XADD', KEYS[1], 'MAXLEN', '~', 1000000, '*', 'production', prod, 'run', run, 'statut', 'PENDING')
    remis = remis + 1
  end
end
return remis
