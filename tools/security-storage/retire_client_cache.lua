-- 每次只处理经复核的单个旧客户端缓存。无参数仅预演，返回当前内容标记。
-- 必须已核对环境、归属、旧写入进程退出和恢复点。不得以扫描结果自动提交。
if #KEYS ~= 1 or not string.match(KEYS[1], '^in:client_details:[^:]+$') then
    return 'outside_scope'
end
local key = KEYS[1]
if redis.call('PTTL', key) ~= -1 or redis.call('TYPE', key).ok ~= 'string' then
    return 'skip'
end
-- 仅用于比较本次观测的内容是否已变化。标记留在受控清单中。
local version = redis.sha1hex(key .. '\0' .. redis.call('GET', key))
if #ARGV == 0 then return version end
if #ARGV ~= 2 or ARGV[1] ~= 'apply' or ARGV[2] ~= version then return 'conflict' end
redis.call('UNLINK', key)
return 'retired'
