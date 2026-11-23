-- WAITING -> PENDING d'un run AGENT prêt, mis dans la file de SON agent (app0000:pret:AGENT:<agent>).
-- KEYS[1] = hash du run, KEYS[2] = flux des événements, KEYS[3] = file de l'agent
-- ARGV[1] = score, ARGV[2] = maintenant (ms), ARGV[3] = id de production, ARGV[4] = id du run, ARGV[5] = id de l'agent
-- Retour : 1 si fait, 0 si le run n'est plus WAITING (ou absent).
if redis.call('HGET', KEYS[1], 'statut') ~= 'WAITING' then
  return 0
end
redis.call('HSET', KEYS[1], 'statut', 'PENDING', 'pretLe', ARGV[2], 'scorePret', ARGV[1], 'agentCible', ARGV[5])
redis.call('ZADD', KEYS[3], ARGV[1], ARGV[3] .. ':' .. ARGV[4])
redis.call('XADD', KEYS[2], 'MAXLEN', '~', 1000000, '*', 'production', ARGV[3], 'run', ARGV[4], 'statut', 'PENDING')
return 1
