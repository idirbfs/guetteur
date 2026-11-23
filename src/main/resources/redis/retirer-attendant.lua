-- Retire un attendant ; la fille quitte les filles à conclure quand il n'en reste aucun.
-- KEYS[1] = attendants de la fille, KEYS[2] = filles à conclure ; ARGV[1] = attendant, ARGV[2] = id de la fille
redis.call('SREM', KEYS[1], ARGV[1])
if redis.call('SCARD', KEYS[1]) == 0 then
  redis.call('SREM', KEYS[2], ARGV[2])
end
return 1
