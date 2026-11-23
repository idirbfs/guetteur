-- Reprise des prises périmées : un run PENDING qui porte encore un jeton de prise posé avant le seuil est remis dans sa file
-- à son rang d'origine, son jeton est retiré (l'ancien porteur ne peut plus le démarrer), compteur K8S rendu.
-- KEYS[1] = zset des prises (score = instant ms), KEYS[2] = compteur global K8S
-- ARGV[1] = seuil (ms : maintenant - délai), ARGV[2] = nombre maximal de prises examinées
-- Retour : nombre de runs remis en file.
local remis = 0
local perimees = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2]))
for _, membre in ipairs(perimees) do
  redis.call('ZREM', KEYS[1], membre)
  local sep = string.find(membre, ':', 1, true)
  local cle = 'app0000:{p' .. string.sub(membre, 1, sep - 1) .. '}:run:' .. string.sub(membre, sep + 1)
  if redis.call('HGET', cle, 'statut') == 'PENDING' and redis.call('HEXISTS', cle, 'jeton') == 1 then
    redis.call('HDEL', cle, 'jeton')
    local type = redis.call('HGET', cle, 'type')
    redis.call('ZADD', 'app0000:pret:' .. type, redis.call('HGET', cle, 'scorePret') or '0', membre)
    if type == 'K8S_JOB' and tonumber(redis.call('GET', KEYS[2]) or '0') > 0 then
      redis.call('DECR', KEYS[2])
    end
    remis = remis + 1
  end
end
return remis
