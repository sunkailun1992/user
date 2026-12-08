package com.kellen.auth.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kellen.auth.entity.AuthResource;
import com.kellen.auth.entity.AuthRole;
import com.kellen.auth.entity.AuthRoleDataScope;
import com.kellen.auth.entity.AuthRoleResource;
import com.kellen.auth.entity.AuthUserRole;
import com.kellen.auth.entity.bo.AuthRoleDataScopeSyncBO;
import com.kellen.auth.entity.bo.AuthRoleResourceBO;
import com.kellen.auth.entity.bo.AuthRoleResourceSyncBO;
import com.kellen.auth.entity.bo.AuthUserRoleBO;
import com.kellen.auth.entity.bo.AuthUserRoleSyncBO;
import com.kellen.auth.entity.enums.AuthResourceCategoryEnum;
import com.kellen.auth.entity.enums.AuthStateEnum;
import com.kellen.auth.entity.vo.AuthResourceVO;
import com.kellen.auth.mapper.AuthResourceMapper;
import com.kellen.auth.mapper.AuthRoleDataScopeMapper;
import com.kellen.auth.mapper.AuthRoleMapper;
import com.kellen.auth.mapper.AuthRoleResourceMapper;
import com.kellen.auth.mapper.AuthUserRoleMapper;
import com.kellen.auth.service.AuthSecurityContextInvalidator;
import com.kellen.auth.service.AuthGrantService;
import com.kellen.auth.service.results.AuthResourceServiceResults;
import com.kellen.datapermission.DataPermissionContextHolder;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 授权关系业务服务实现。
 *
 * @author sunkailun
 * @className AuthGrantServiceImpl
 * @time 2026/05/26
 */
@Service
public class AuthGrantServiceImpl implements AuthGrantService {

    /**
     * 后端资源分类。
     */
    private static final AuthResourceCategoryEnum BACKEND_RESOURCE = AuthResourceCategoryEnum.BACKEND;

    /**
     * 用户角色Mapper。
     */
    private final AuthUserRoleMapper authUserRoleMapper;

    /**
     * 角色资源Mapper。
     */
    private final AuthRoleResourceMapper authRoleResourceMapper;

    /**
     * 角色自定义数据范围Mapper。
     */
    private final AuthRoleDataScopeMapper authRoleDataScopeMapper;

    /**
     * 资源Mapper。
     */
    private final AuthResourceMapper authResourceMapper;

    /**
     * 角色Mapper（只取启用的角色）。
     */
    private final AuthRoleMapper authRoleMapper;

    /**
     * 资源结果转换增强。
     */
    private final AuthResourceServiceResults authResourceServiceResults;

    /**
     * 业务上下文缓存失效通知。
     */
    private final AuthSecurityContextInvalidator securityContextInvalidator;

    /**
     * 构造授权关系业务服务。
     *
     * @param authUserRoleMapper         用户角色Mapper
     * @param authRoleResourceMapper     角色资源Mapper
     * @param authRoleDataScopeMapper    角色自定义数据范围Mapper
     * @param authResourceMapper         资源Mapper
     * @param authRoleMapper             角色Mapper
     * @param authResourceServiceResults 资源结果转换增强
     * @param securityContextInvalidator 业务上下文缓存失效通知
     */
    public AuthGrantServiceImpl(AuthUserRoleMapper authUserRoleMapper,
                                AuthRoleResourceMapper authRoleResourceMapper,
                                AuthRoleDataScopeMapper authRoleDataScopeMapper,
                                AuthResourceMapper authResourceMapper,
                                AuthRoleMapper authRoleMapper,
                                AuthResourceServiceResults authResourceServiceResults,
                                AuthSecurityContextInvalidator securityContextInvalidator) {
        // 保存用户角色Mapper。
        this.authUserRoleMapper = authUserRoleMapper;
        // 保存角色资源Mapper。
        this.authRoleResourceMapper = authRoleResourceMapper;
        // 保存角色自定义数据范围Mapper。
        this.authRoleDataScopeMapper = authRoleDataScopeMapper;
        // 保存资源Mapper。
        this.authResourceMapper = authResourceMapper;
        // 保存角色Mapper。
        this.authRoleMapper = authRoleMapper;
        // 保存资源结果转换增强。
        this.authResourceServiceResults = authResourceServiceResults;
        // 保存业务上下文缓存失效通知。
        this.securityContextInvalidator = securityContextInvalidator;
    }

    /**
     * 绑定用户角色。
     *
     * @param bo 用户角色授权参数
     * @return 是否成功
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Boolean bindUserRole(AuthUserRoleBO bo) {
        // 调用内部绑定方法。
        bindUserRole(bo.getTenantId(), bo.getUserId(), bo.getRoleId());
        // 用户的角色变了：该用户换版本。
        securityContextInvalidator.user(bo.getUserId());
        // 返回成功。
        return true;
    }

    /**
     * 查询用户已绑定角色ID列表。
     *
     * @param tenantId 租户ID
     * @param userId   用户ID
     * @return 角色ID列表
     */
    @Override
    public List<String> listUserRoleIds(String tenantId, String userId) {
        try {
            // 授权关系是认证配置数据，编辑回显不能被业务数据权限过滤。
            DataPermissionContextHolder.ignore();
            // 设置目标租户上下文。
            TenantContextHolder.setTenantId(tenantId);
            // 查询当前用户绑定的角色ID列表。
            return authUserRoleMapper.selectList(new LambdaQueryWrapper<AuthUserRole>().eq(AuthUserRole::getUserId, userId))
                    .stream()
                    .map(AuthUserRole::getRoleId)
                    .filter(StringUtils::isNotBlank)
                    .distinct()
                    .toList();
        } finally {
            // 清理上下文。
            TenantContextHolder.clear();
            DataPermissionContextHolder.clear();
        }
    }

    /**
     * 按完整角色ID列表同步用户角色关系。
     *
     * @param bo 用户角色同步授权参数
     * @return 是否成功
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Boolean syncUserRoles(AuthUserRoleSyncBO bo) {
        // 过滤空角色ID并去重，避免重复授权关系。
        List<String> roleIds = bo.getRoleIds().stream().filter(StringUtils::isNotBlank).distinct().toList();
        try {
            // 授权关系是认证配置数据，覆盖同步不能被业务数据权限过滤。
            DataPermissionContextHolder.ignore();
            // 设置目标租户上下文，保持后续插入自动填充租户ID一致。
            TenantContextHolder.setTenantId(bo.getTenantId());
            // 物理删除旧关系，保存时以当前勾选结果作为完整授权集合。
            authUserRoleMapper.deleteByUserId(bo.getTenantId(), bo.getUserId());
            // 补齐当前勾选的用户角色关系。
            roleIds.forEach(roleId -> insertUserRole(bo.getUserId(), roleId));
            // 用户的角色变了：该用户换版本。
            securityContextInvalidator.user(bo.getUserId());
            // 返回成功。
            return true;
        } finally {
            // 清理上下文。
            TenantContextHolder.clear();
            DataPermissionContextHolder.clear();
        }
    }

    /**
     * 绑定角色资源。
     *
     * @param bo 角色资源授权参数
     * @return 是否成功
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Boolean bindRoleResource(AuthRoleResourceBO bo) {
        // 调用内部绑定方法。
        bindRoleResource(bo.getTenantId(), bo.getRoleId(), bo.getResourceId());
        // 角色的权限变了：角色下的用户换版本。
        securityContextInvalidator.roleMembers(List.of(bo.getRoleId()));
        // 返回成功。
        return true;
    }

    /**
     * 查询角色已绑定资源ID列表。
     *
     * @param tenantId 租户ID
     * @param roleId   角色ID
     * @return 资源ID列表
     */
    @Override
    public List<String> listRoleResourceIds(String tenantId, String roleId) {
        String previousTenant = TenantContextHolder.getTenantId();
        boolean previousIgnore = TenantContextHolder.isIgnore();
        try {
            TenantContextHolder.clearIgnore();
            TenantContextHolder.setTenantId(tenantId);
            return authRoleResourceMapper.selectResourceIdsByRoleId(tenantId, roleId);
        } finally {
            TenantContextHolder.setTenantId(previousTenant);
            if (previousIgnore) TenantContextHolder.ignore(); else TenantContextHolder.clearIgnore();
        }
    }

    /**
     * 按完整资源ID列表同步角色资源关系。
     *
     * @param bo 角色资源同步授权参数
     * @return 是否成功
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Boolean syncRoleResources(AuthRoleResourceSyncBO bo) {
        // 过滤空资源ID并去重，避免前端重复勾选或传入空值导致脏关系。
        List<String> resourceIds = bo.getResourceIds().stream().filter(StringUtils::isNotBlank).distinct().toList();
        try {
            // 设置目标租户上下文，保持后续插入自动填充租户ID一致。
            TenantContextHolder.setTenantId(bo.getTenantId());
            // 删除未保留的角色资源关系，保存时以当前勾选结果作为完整授权集合。
            authRoleResourceMapper.deleteByRoleIdAndResourceIdNotIn(bo.getTenantId(), bo.getRoleId(), resourceIds);
            // 补齐当前勾选但数据库缺失的角色资源关系。
            resourceIds.forEach(resourceId -> bindRoleResource(bo.getTenantId(), bo.getRoleId(), resourceId));
            // 角色的权限变了：角色下的用户换版本。
            securityContextInvalidator.roleMembers(List.of(bo.getRoleId()));
            // 返回成功。
            return true;
        } finally {
            // 清理租户上下文。
            TenantContextHolder.clear();
        }
    }

    /**
     * 查询角色自定义数据范围部门ID列表。
     *
     * @param tenantId 租户ID
     * @param roleId   角色ID
     * @return 部门ID列表
     */
    @Override
    public List<String> listRoleDataScopeDeptIds(String tenantId, String roleId) {
        try {
            DataPermissionContextHolder.ignore(); // 授权配置表回显不能被业务数据权限过滤。
            TenantContextHolder.setTenantId(tenantId); // 设置目标租户上下文。
            return authRoleDataScopeMapper.selectList(new LambdaQueryWrapper<AuthRoleDataScope>().eq(AuthRoleDataScope::getRoleId, roleId))
                    .stream()
                    .map(AuthRoleDataScope::getDeptId)
                    .filter(StringUtils::isNotBlank)
                    .distinct()
                    .toList(); // 返回当前角色绑定的部门ID列表。
        } finally {
            TenantContextHolder.clear(); // 清理租户上下文。
            DataPermissionContextHolder.clear(); // 清理数据权限忽略标记。
        }
    }

    /**
     * 按完整部门ID列表同步角色自定义数据范围。
     *
     * @param bo 角色数据范围同步参数
     * @return 是否成功
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Boolean syncRoleDataScopes(AuthRoleDataScopeSyncBO bo) {
        List<String> deptIds = bo.getDeptIds().stream().filter(StringUtils::isNotBlank).distinct().toList(); // 过滤空部门ID并去重。
        try {
            TenantContextHolder.setTenantId(bo.getTenantId()); // 设置目标租户上下文。
            authRoleDataScopeMapper.deleteByRoleId(bo.getTenantId(), bo.getRoleId()); // 物理删除旧关系，避免逻辑删除记录占用唯一索引。
            deptIds.forEach(deptId -> insertRoleDataScope(bo.getRoleId(), deptId)); // 补齐当前提交的部门关系。
            securityContextInvalidator.roleMembers(List.of(bo.getRoleId())); // 角色的自定义数据范围变了：角色下的用户换版本。
            return true; // 返回同步成功。
        } finally {
            TenantContextHolder.clear(); // 清理租户上下文。
        }
    }

    /**
     * 查询用户拥有的资源：只经启用的角色、只取启用的资源；停用的角色或资源既不给权限码，也不出现在菜单里
     * （同 RuoYi-Vue 按角色与菜单状态过滤权限，芋道去掉停用角色并用 {@code filterDisableMenus} 去掉停用菜单）。
     *
     * @param userId 用户ID
     * @return 资源列表
     */
    @Override
    public List<AuthResource> findResourcesByUserId(String userId) {
        // 进入前已在忽略（如业务上下文计算的 AuthQueryScope 里）：出来时不能清掉外层的标记，否则外层之后的查询被数据权限过滤。
        boolean ignoredBefore = DataPermissionContextHolder.isIgnore();
        try {
            // 授权配置表是认证基础数据，登录和当前资源查询不能被业务数据权限过滤。
            DataPermissionContextHolder.ignore();
            // 查询用户角色关系。
            List<AuthUserRole> userRoles = authUserRoleMapper.selectList(new LambdaQueryWrapper<AuthUserRole>().eq(AuthUserRole::getUserId, userId));
            // 提取角色ID集合。
            Set<String> boundRoleIds = userRoles.stream().map(AuthUserRole::getRoleId).filter(StringUtils::isNotBlank).collect(Collectors.toSet());
            // 只保留启用的角色。
            Set<String> roleIds = boundRoleIds.isEmpty() ? Set.of() : authRoleMapper.selectList(new LambdaQueryWrapper<AuthRole>()
                    .in(AuthRole::getId, boundRoleIds).eq(AuthRole::getState, AuthStateEnum.启用))
                    .stream().map(AuthRole::getId).collect(Collectors.toSet());
            // 无启用角色时返回空资源。
            if (roleIds.isEmpty()) {
                // 返回空列表。
                return List.of();
            }
            // 查询角色资源关系。
            List<AuthRoleResource> roleResources = authRoleResourceMapper.selectList(new LambdaQueryWrapper<AuthRoleResource>().in(AuthRoleResource::getRoleId, roleIds));
            // 提取资源ID集合。
            Set<String> resourceIds = roleResources.stream().map(AuthRoleResource::getResourceId).collect(Collectors.toSet());
            // 无资源时返回空列表。
            if (resourceIds.isEmpty()) {
                // 返回空列表。
                return List.of();
            }
            // 查询启用的资源详情。
            return authResourceMapper.selectList(new LambdaQueryWrapper<AuthResource>().in(AuthResource::getId, resourceIds)
                    .eq(AuthResource::getState, AuthStateEnum.启用).orderByAsc(AuthResource::getSort));
        } finally {
            // 只清自己设的忽略标记。
            if (!ignoredBefore) {
                DataPermissionContextHolder.clear();
            }
        }
    }

    /**
     * 提取后端权限码。
     *
     * @param resources 资源列表
     * @return 权限码列表
     */
    @Override
    public List<String> toPermissionCodes(List<AuthResource> resources) {
        // 过滤后端资源并提取非空权限码。
        return resources.stream().filter(resource -> BACKEND_RESOURCE == resource.getResourceCategory()).map(AuthResource::getCode).filter(StringUtils::isNotBlank).distinct().toList();
    }

    /**
     * 转换指定分类的资源展示结果。
     *
     * @param resources 资源列表
     * @param category  资源分类
     * @return 资源展示结果
     */
    @Override
    public List<AuthResourceVO> toResourceViews(List<AuthResource> resources, AuthResourceCategoryEnum category) {
        // 按分类过滤并转换为资源响应对象。
        return resources.stream().filter(resource -> category == resource.getResourceCategory()).sorted(Comparator.comparing(resource -> resource.getSort() == null ? 0 : resource.getSort())).map(authResourceServiceResults::toVO).toList();
    }

    /**
     * 绑定用户角色。
     *
     * @param tenantId 租户ID
     * @param userId   用户ID
     * @param roleId   角色ID
     */
    public void bindUserRole(String tenantId, String userId, String roleId) {
        try {
            // 授权关系是认证配置数据，不能被业务数据权限过滤。
            DataPermissionContextHolder.ignore();
            // 设置目标租户上下文。
            TenantContextHolder.setTenantId(tenantId);
            // 插入用户角色关系。
            insertUserRole(userId, roleId);
        } finally {
            // 清理租户上下文。
            TenantContextHolder.clear();
            // 清理数据权限忽略标记。
            DataPermissionContextHolder.clear();
        }
    }

    /**
     * 插入用户角色关系。
     *
     * @param userId 用户ID
     * @param roleId 角色ID
     */
    private void insertUserRole(String userId, String roleId) {
        // 查询关系是否已存在。
        AuthUserRole exists = authUserRoleMapper.selectOne(new LambdaQueryWrapper<AuthUserRole>().eq(AuthUserRole::getUserId, userId).eq(AuthUserRole::getRoleId, roleId).last("LIMIT 1"));
        // 已存在则不重复插入。
        if (exists != null) {
            // 直接返回。
            return;
        }
        // 创建用户角色关系。
        AuthUserRole userRole = new AuthUserRole();
        // 设置用户ID。
        userRole.setUserId(userId);
        // 设置角色ID。
        userRole.setRoleId(roleId);
        // 设置关系编码。
        userRole.setCode(userId + ":" + roleId);
        // 插入关系。
        authUserRoleMapper.insert(userRole);
    }

    /**
     * 绑定角色资源。
     *
     * @param tenantId   租户ID
     * @param roleId     角色ID
     * @param resourceId 资源ID
     */
    public void bindRoleResource(String tenantId, String roleId, String resourceId) {
        try {
            // 设置目标租户上下文。
            TenantContextHolder.setTenantId(tenantId);
            // 查询关系是否已存在。
            AuthRoleResource exists = authRoleResourceMapper.selectOne(new LambdaQueryWrapper<AuthRoleResource>().eq(AuthRoleResource::getRoleId, roleId).eq(AuthRoleResource::getResourceId, resourceId).last("LIMIT 1"));
            // 已存在则不重复插入。
            if (exists != null) {
                // 直接返回。
                return;
            }
            // 清理历史逻辑删除关系，避免唯一索引阻止重新授权。
            authRoleResourceMapper.deleteByRoleIdAndResourceId(tenantId, roleId, resourceId);
            // 创建角色资源关系。
            AuthRoleResource roleResource = new AuthRoleResource();
            // 设置角色ID。
            roleResource.setRoleId(roleId);
            // 设置资源ID。
            roleResource.setResourceId(resourceId);
            // 设置关系编码。
            roleResource.setCode(roleId + ":" + resourceId);
            // 插入关系。
            authRoleResourceMapper.insert(roleResource);
        } finally {
            // 清理租户上下文。
            TenantContextHolder.clear();
        }
    }

    /**
     * 插入角色自定义数据范围关系。
     *
     * @param roleId 角色ID
     * @param deptId 部门ID
     * @return void
     * @author sunkailun
     */
    private void insertRoleDataScope(String roleId, String deptId) {
        AuthRoleDataScope roleDataScope = new AuthRoleDataScope(); // 创建角色数据范围关系实体。
        roleDataScope.setRoleId(roleId); // 设置角色ID。
        roleDataScope.setDeptId(deptId); // 设置部门ID。
        roleDataScope.setCode(roleId + ":" + deptId); // 设置关系编码。
        authRoleDataScopeMapper.insert(roleDataScope); // 插入关系。
    }
}
