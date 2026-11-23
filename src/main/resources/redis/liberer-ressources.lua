-- Rend tous les jetons d'un run (compensation, fin, retry) : quantité retirée de chaque ressource, ressource signalée
-- comme libérée (ses attentes seront réévaluées). Idempotent : sans jeton, ne fait rien.
-- KEYS[1] = hash du run
-- ARGV[1] = id de production, ARGV[2] = id du run
-- Retour : nombre de ressources rendues.
local liste = redis.call('HGET', KEYS[1], 'ressources')
if not liste or liste == '' then
  return 0
end
local champ = ARGV[1] .. ':' .. ARGV[2]
local rendues = 0
for id in string.gmatch(liste, '(%d+):%d+') do
  local cle = 'app0000:ressource:' .. id
  local jeton = redis.call('HGET', cle, champ)
  if jeton then
    local quantite = tonumber(string.match(jeton, '^(%d+)|'))
    redis.call('HDEL', cle, champ)
    redis.call('HINCRBY', cle, 'u', -quantite)
    redis.call('SADD', 'app0000:ressourcesLiberees', id)
    rendues = rendues + 1
  end
end
redis.call('HDEL', KEYS[1], 'ressources')
return rendues
