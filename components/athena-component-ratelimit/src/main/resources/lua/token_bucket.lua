-- 令牌桶：一次调用完成补令牌、扣减、写回，保证多实例并发下不超发
-- KEYS[1] 桶键
-- ARGV[1] 桶容量 burst
-- ARGV[2] 每秒补充令牌数 permits
-- ARGV[3] 当前时间（毫秒）
-- ARGV[4] 本次请求令牌数 requested
-- ARGV[5] 键过期时间（秒）
local capacity = tonumber(ARGV[1])
local permits = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
local requested = tonumber(ARGV[4])
local ttl = tonumber(ARGV[5])

local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(data[1])
local ts = tonumber(data[2])
if tokens == nil then
    tokens = capacity
end
if ts == nil then
    ts = now
end

local elapsed = math.max(0, now - ts)
tokens = math.min(capacity, tokens + elapsed / 1000 * permits)

local allowed = 0
if tokens >= requested then
    tokens = tokens - requested
    allowed = 1
end

redis.call('HMSET', KEYS[1], 'tokens', tokens, 'ts', now)
redis.call('EXPIRE', KEYS[1], ttl)
return allowed