package com.kellen.database;

import com.kellen.auth.entity.AuthDept;
import com.kellen.auth.entity.AuthResource;
import com.kellen.auth.entity.AuthRole;
import com.kellen.auth.entity.AuthRoleDataScope;
import com.kellen.auth.entity.AuthRoleResource;
import com.kellen.auth.entity.AuthTenant;
import com.kellen.auth.entity.AuthUser;
import com.kellen.auth.entity.AuthUserRole;
import com.kellen.auth.entity.AuthUserTenant;
import com.kellen.entity.TenantEntityBase;

import java.util.List;

/** 本服务的全部数据库实体：单元测试核对它们不重复声明公共字段，容器集成测试核对每个字段都有对应的列。新增实体时加在这里。 */
public final class AuthEntities {

    /** 九个认证实体，都直接或间接继承租户基类。 */
    public static final List<Class<? extends TenantEntityBase>> ALL = List.of(AuthDept.class, AuthResource.class,
            AuthRole.class, AuthRoleDataScope.class, AuthRoleResource.class, AuthTenant.class, AuthUser.class,
            AuthUserRole.class, AuthUserTenant.class);

    private AuthEntities() {
    }
}
