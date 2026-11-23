-- Verrou court : pris s'il est libre, prolongé s'il est déjà détenu par l'appelant, refusé sinon.
-- KEYS[1] = clé du verrou ; ARGV[1] = détenteur, ARGV[2] = durée (ms)
-- Retour : 1 si l'appelant détient le verrou, 0 sinon.
local v = redis.call('GET', KEYS[1])
if v == false then
  redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
  return 1
elseif v == ARGV[1] then
  redis.call('PEXPIRE', KEYS[1], ARGV[2])
  return 1
end
return 0
