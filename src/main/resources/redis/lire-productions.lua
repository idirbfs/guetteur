-- Lecture en bloc de productions et de leurs runs (lecture seule, aucun effet).
-- ARGV[1] = nombre n de chaînes du filtre (0 = toutes), ARGV[2..n+1] = ids de chaînes, puis les ids de production.
-- Retour : pour chaque production retenue {id, champs de la production (liste à plat), {{id du run, champs (liste à plat)}...}}.
local n = tonumber(ARGV[1])
local filtre = {}
for i = 1, n do
  filtre[ARGV[1 + i]] = true
end
local res = {}
for i = 2 + n, #ARGV do
  local id = ARGV[i]
  local base = 'app0000:{p' .. id .. '}:'
  local prod = redis.call('HGETALL', base .. 'prod')
  if #prod > 0 then
    local chaine
    for j = 1, #prod, 2 do
      if prod[j] == 'chaine' then
        chaine = prod[j + 1]
      end
    end
    if n == 0 or filtre[chaine] then
      local runs = {}
      for _, rid in ipairs(redis.call('SMEMBERS', base .. 'runs')) do
        runs[#runs + 1] = {rid, redis.call('HGETALL', base .. 'run:' .. rid)}
      end
      res[#res + 1] = {id, prod, runs}
    end
  end
end
return res
