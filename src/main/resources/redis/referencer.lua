-- Référence de sortie d'un run encore RUNNING (ex. Job K8S créé), sans changer son statut.
-- KEYS[1] = hash du run ; ARGV[1] = référence. Retour : 1 si écrite, 0 si le run n'est plus RUNNING.
if redis.call('HGET', KEYS[1], 'statut') ~= 'RUNNING' then
  return 0
end
redis.call('HSET', KEYS[1], 'sortie', ARGV[1])
return 1
