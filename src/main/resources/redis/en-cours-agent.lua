-- Runs RUNNING figés sur l'agent : retire de l'ensemble les membres périmés, renvoie le compte.
-- KEYS[1] = ensemble des runs en cours de l'agent ; ARGV[1] = id agent
for _, membre in ipairs(redis.call('SMEMBERS', KEYS[1])) do
  local p, r = string.match(membre, '^(%d+):(%d+)$')
  local h = 'app0000:{p' .. p .. '}:run:' .. r
  if redis.call('HGET', h, 'statut') ~= 'RUNNING' or redis.call('HGET', h, 'agent') ~= ARGV[1] then
    redis.call('SREM', KEYS[1], membre)
  end
end
return redis.call('SCARD', KEYS[1])
