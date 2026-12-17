package com.tongji.admin.mapper;

import com.tongji.admin.dto.AdminKnowPostItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 后台管理查询。文章写入统一经 KnowPostService 执行。
 */
@Mapper
public interface AdminKnowPostMapper {

    /** 查询某知文是否存在（用于操作前校验）。 */
    Long findCreatorIdById(@Param("id") long id);

    /** 后台知文列表：按关键字（标题）/状态/可见性/作者筛选，分页，按创建时间倒序。 */
    List<AdminKnowPostItem> listPage(@Param("keyword") String keyword,
                                     @Param("status") String status,
                                     @Param("visible") String visible,
                                     @Param("creatorId") Long creatorId,
                                     @Param("offset") int offset,
                                     @Param("size") int size);

    /** listPage 对应计数。 */
    long countPage(@Param("keyword") String keyword,
                   @Param("status") String status,
                   @Param("visible") String visible,
                   @Param("creatorId") Long creatorId);

    /** 统计全部知文数。 */
    long countAll();

    /** 统计已发布知文数。 */
    long countPublished();
}
