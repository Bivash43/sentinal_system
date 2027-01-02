local current = redis.call('INCR', KEYS[1])
local ttl = redis.call('TTL', KEYS[1])
if current == 1 or ttl < 0 then
    local window = tonumber(ARGV[1])
    redis.call('EXPIRE', KEYS[1], window)
    ttl = window
end
return {current, ttl}
