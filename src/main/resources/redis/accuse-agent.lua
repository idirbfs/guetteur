-- Accusés d'un lancement, tous des CAS sur le lancementId figé dans le hash du run (RUNNING sous CE lancement).
-- KEYS[1] = index du lancement
-- ARGV[1] = action : 'recu' (ARGV[2] = id agent, ARGV[3] = maintenant ms), 'renvoi' (ARGV[2] = limite ms, ARGV[3] = maintenant ms),
-- 'demarrage' (ARGV[2] = début ISO-8601, ARGV[3] = '1' si ARGV[4] = sortie à écrire)
-- ARGV[5] = lancementId
-- Retour : 1 si fait, 0 sinon.
local membre = redis.call('GET', KEYS[1])
if not membre then
  return 0
end
local p, r = string.match(membre, '^(%d+):(%d+)$')
local h = 'app0000:{p' .. p .. '}:run:' .. r
if redis.call('HGET', h, 'statut') ~= 'RUNNING' or redis.call('HGET', h, 'lancementId') ~= ARGV[5] then
  return 0
end
if ARGV[1] == 'recu' then
  if redis.call('HGET', h, 'agent') ~= ARGV[2] or redis.call('HGET', h, 'recuLe') ~= '' then
    return 0
  end
  redis.call('HSET', h, 'recuLe', ARGV[3])
elseif ARGV[1] == 'renvoi' then
  if redis.call('HGET', h, 'recuLe') ~= '' or tonumber(redis.call('HGET', h, 'remisLe') or '0') >= tonumber(ARGV[2]) then
    return 0
  end
  redis.call('HSET', h, 'remisLe', ARGV[3])
else
  redis.call('HSET', h, 'debut', ARGV[2])
  if ARGV[3] == '1' then
    redis.call('HSET', h, 'sortie', ARGV[4])
  end
end
return 1
