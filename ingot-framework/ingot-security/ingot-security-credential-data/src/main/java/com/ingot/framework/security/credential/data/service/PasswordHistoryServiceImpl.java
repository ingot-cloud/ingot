package com.ingot.framework.security.credential.data.service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.ingot.framework.security.credential.data.mapper.PasswordHistoryMapper;
import com.ingot.framework.security.credential.model.domain.PasswordHistory;
import com.ingot.framework.security.credential.service.PasswordHistoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 密码历史服务实现（通用，基于 MyBatis-Plus）
 *
 * @author jymot
 * @since 2026-01-24
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PasswordHistoryServiceImpl implements PasswordHistoryService {

    private final PasswordHistoryMapper mapper;
    private final PasswordEncoder passwordEncoder;

    @Override
    public List<PasswordHistory> getRecentHistory(Long userId, int limit) {
        requirePositive(limit);
        log.debug("获取用户密码历史 - userId: {}, limit: {}", userId, limit);

        return mapper.selectList(
                Wrappers.<PasswordHistory>lambdaQuery()
                        .eq(PasswordHistory::getUserId, userId)
                        .orderByDesc(PasswordHistory::getVersion, PasswordHistory::getId)
                        .last("LIMIT " + limit)
        );
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void saveHistory(Long userId, String password, int maxRecords) {
        saveEncodedHistory(userId, passwordEncoder.encode(password), null, maxRecords);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void saveEncodedHistory(Long userId, String encoded, String previousEncoded, int maxRecords) {
        requirePositive(maxRecords);
        List<PasswordHistory> rows = new java.util.ArrayList<>(mapper.selectList(
                Wrappers.<PasswordHistory>lambdaQuery().eq(PasswordHistory::getUserId, userId)
                        .orderByDesc(PasswordHistory::getVersion, PasswordHistory::getId).last("FOR UPDATE")));
        long version = rows.isEmpty() ? 0L : rows.getFirst().getVersion();
        // 缩容按版本淘汰，不按槽号截断。旧槽号可以大于新容量。
        while (rows.size() > maxRecords) {
            if (mapper.deleteById(rows.removeLast().getId()) != 1)
                throw new IllegalStateException("Password history shrink failed");
        }
        if (maxRecords > 1 && previousEncoded != null
                && (rows.isEmpty() || !previousEncoded.equals(rows.getFirst().getPasswordHash()))) {
            version = Math.incrementExact(version);
            append(userId, rows, previousEncoded, maxRecords, version);
        }
        append(userId, rows, encoded, maxRecords, Math.incrementExact(version));
    }

    private void append(Long userId, List<PasswordHistory> rows, String hash, int capacity, long version) {
        var now = LocalDateTime.now(ZoneOffset.UTC);
        boolean reuse = rows.size() == capacity;
        var row = reuse ? rows.removeLast() : new PasswordHistory();
        if (!reuse) {
            var slots = new java.util.HashSet<Integer>();
            for (var item : rows) slots.add(item.getSequenceNumber());
            int slot = 1;
            while (slots.contains(slot)) slot++;
            row.setSequenceNumber(slot);
            row.setUserId(userId);
            row.setCreatedAt(now);
        }
        row.setPasswordHash(hash);
        row.setVersion(version);
        row.setUpdatedAt(now);
        int written = reuse ? mapper.updateById(row) : mapper.insert(row);
        if (written != 1) throw new IllegalStateException("Password history write failed");
        rows.addFirst(row);
    }

    private static void requirePositive(int limit) {
        if (limit < 1) throw new IllegalArgumentException("Password history size must be positive");
    }

    @Override
    public boolean isPasswordUsed(Long userId, String password, int checkCount) {
        log.debug("检查密码是否已使用 - userId: {}, checkCount: {}", userId, checkCount);

        List<PasswordHistory> histories = getRecentHistory(userId, checkCount);

        boolean used = histories.stream()
                .anyMatch(h -> passwordEncoder.matches(password, h.getPasswordHash()));

        log.debug("密码检查结果 - used: {}", used);
        return used;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteByUserId(Long userId) {
        log.info("删除用户密码历史 - userId: {}", userId);

        mapper.delete(
                Wrappers.<PasswordHistory>lambdaQuery()
                        .eq(PasswordHistory::getUserId, userId)
        );
    }
}
