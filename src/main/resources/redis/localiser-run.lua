-- Production d'un run quel que soit son statut : runs en cours, puis productions actives, puis productions closes à archiver
-- (balayage assumé, action d'opérateur rare).
-- KEYS[1] = hash run -> production, KEYS[2] = zset des productions actives, KEYS[3] = flux d'archivage ; ARGV[1] = id du run
-- Retour : id de la production, 0 si inconnue.
local p = redis.call('HGET', KEYS[1], ARGV[1])
if p then
  return tonumber(p)
end
for _, prod in ipairs(redis.call('ZRANGE', KEYS[2], 0, -1)) do
  if redis.call('SISMEMBER', 'app0000:{p' .. prod .. '}:runs', ARGV[1]) == 1 then
    return tonumber(prod)
  end
end
for _, e in ipairs(redis.call('XRANGE', KEYS[3], '-', '+')) do
  local prod = e[2][2]
  if redis.call('SISMEMBER', 'app0000:{p' .. prod .. '}:runs', ARGV[1]) == 1 then
    return tonumber(prod)
  end
end
return 0
