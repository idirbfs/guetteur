-- Supprime les clés d'une production (hash, runs, attente, index des actives, à évaluer et de la chaîne) et fait expirer
-- (ou supprime) sa clé d'unicité et, si elle vaut cette occurrence ou moins, la dernière occurrence de (chaîne, date).
-- Sans force, refuse une production non terminale (reprise par un opérateur avant l'archivage : l'état actif reste seul).
-- KEYS[1] = hash prod, KEYS[2] = set des runs, KEYS[3] = hash attente, KEYS[4] = zset actives,
-- KEYS[5] = set des actives de la chaîne, KEYS[6] = zset à évaluer, KEYS[7] = set des productions de la chaîne,
-- KEYS[8] = clé d'unicité, KEYS[9] = dernière occurrence (chaîne, date), KEYS[10..] = hash des runs
-- ARGV[1] = id de production, ARGV[2] = garde en secondes (0 = suppression immédiate), ARGV[3] = occurrence,
-- ARGV[4] = 1 pour forcer (suppression d'une application)
-- Retour : -1 production absente, 0 refusée (non terminale), 1 purgée.
local statut = redis.call('HGET', KEYS[1], 'statut')
if not statut then
  return -1
end
if ARGV[4] ~= '1' and statut ~= 'DONE_OK' and statut ~= 'DONE_KO' and statut ~= 'ABORTED' and statut ~= 'SKIPPED' then
  return 0
end
for k = 10, #KEYS do
  redis.call('DEL', KEYS[k])
end
redis.call('DEL', KEYS[1], KEYS[2], KEYS[3])
redis.call('ZREM', KEYS[4], ARGV[1])
redis.call('SREM', KEYS[5], ARGV[1])
redis.call('ZREM', KEYS[6], ARGV[1])
redis.call('SREM', KEYS[7], ARGV[1])
local garde = tonumber(ARGV[2])
local derniere = redis.call('GET', KEYS[9])
local expire = derniere and tonumber(derniere) <= tonumber(ARGV[3])
if garde <= 0 then
  redis.call('DEL', KEYS[8])
  if expire then
    redis.call('DEL', KEYS[9])
  end
else
  redis.call('EXPIRE', KEYS[8], garde)
  if expire then
    redis.call('EXPIRE', KEYS[9], garde)
  end
end
return 1
