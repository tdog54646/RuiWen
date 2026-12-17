package com.tongji.admin.service;

import com.tongji.admin.dto.AdminKnowPostItem;
import com.tongji.admin.dto.PageResult;
import com.tongji.admin.mapper.AdminKnowPostMapper;
import com.tongji.auth.exception.BusinessException;
import com.tongji.auth.exception.ErrorCode;
import com.tongji.knowpost.service.KnowPostService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 后台内容审核服务（管理员旁路：不校验作者）。
 */
@Service
@RequiredArgsConstructor
public class AdminKnowPostService {

    private final AdminKnowPostMapper adminKnowPostMapper;
    private final KnowPostService posts;

    /**
     * 知文列表/搜索。
     */
    public PageResult<AdminKnowPostItem> list(String keyword, String status, String visible,
                                              Long creatorId, int page, int size) {
        int p = Math.max(page, 1);
        int s = Math.min(Math.max(size, 1), 100);
        int offset = (p - 1) * s;
        long total = adminKnowPostMapper.countPage(keyword, status, visible, creatorId);
        List<AdminKnowPostItem> items = adminKnowPostMapper.listPage(keyword, status, visible, creatorId, offset, s);
        return new PageResult<>(items, total, p, s);
    }

    // 管理接口完成身份校验后，复用作者写通道的事务、权限同步与计数回收。
    @Transactional
    public void updateVisibility(long id, String visible) {
        posts.updateVisibility(requireCreator(id), id, visible);
    }

    @Transactional
    public void updateTop(long id, boolean isTop) {
        posts.updateTop(requireCreator(id), id, isTop);
    }

    @Transactional
    public void delete(long id) {
        posts.delete(requireCreator(id), id);
    }

    private long requireCreator(long id) {
        Long creatorId = adminKnowPostMapper.findCreatorIdById(id);
        if (creatorId == null) {
            throw new BusinessException(ErrorCode.IDENTIFIER_NOT_FOUND, "知文不存在");
        }
        return creatorId;
    }
}
