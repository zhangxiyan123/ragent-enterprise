/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.rag.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.nageoffer.ai.ragent.framework.context.LoginUser;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.exception.ClientException;
import com.nageoffer.ai.ragent.rag.controller.request.RagTraceRunPageRequest;
import com.nageoffer.ai.ragent.rag.controller.vo.RagTraceNodeVO;
import com.nageoffer.ai.ragent.rag.dao.entity.RagTraceNodeDO;
import com.nageoffer.ai.ragent.rag.dao.entity.RagTraceRunDO;
import com.nageoffer.ai.ragent.rag.dao.mapper.RagTraceNodeMapper;
import com.nageoffer.ai.ragent.rag.dao.mapper.RagTraceRunMapper;
import com.nageoffer.ai.ragent.user.dao.mapper.UserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagTraceQueryServiceAuthorizationTest {

    private final RagTraceRunMapper runMapper = mock(RagTraceRunMapper.class);
    private final RagTraceNodeMapper nodeMapper = mock(RagTraceNodeMapper.class);
    private final UserMapper userMapper = mock(UserMapper.class);
    private final RagTraceQueryServiceImpl service = new RagTraceQueryServiceImpl(runMapper, nodeMapper, userMapper);

    @BeforeAll
    static void initializeMybatisLambdaMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), RagTraceRunDO.class);
    }

    @AfterEach
    void clearUser() {
        UserContext.clear();
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void normalUserPageIsAlwaysOwnerScoped() {
        login("user-1", "user");
        when(runMapper.selectPage(any(IPage.class), any())).thenReturn(new Page<>());
        RagTraceRunPageRequest request = new RagTraceRunPageRequest();
        request.setTraceId("trace-filter");

        service.pageRuns(request);

        ArgumentCaptor<LambdaQueryWrapper> wrapper = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(runMapper).selectPage(any(IPage.class), wrapper.capture());
        assertTrue(wrapper.getValue().getSqlSegment().contains("user_id"));
        assertTrue(wrapper.getValue().getParamNameValuePairs().containsValue("user-1"));
        assertTrue(wrapper.getValue().getParamNameValuePairs().containsValue("trace-filter"));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void adminPageRetainsGlobalAccess() {
        login("admin-1", "admin");
        when(runMapper.selectPage(any(IPage.class), any())).thenReturn(new Page<>());

        service.pageRuns(new RagTraceRunPageRequest());

        ArgumentCaptor<LambdaQueryWrapper> wrapper = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(runMapper).selectPage(any(IPage.class), wrapper.capture());
        assertFalse(wrapper.getValue().getSqlSegment().contains("user_id"));
        assertFalse(wrapper.getValue().getParamNameValuePairs().containsValue("admin-1"));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void mixedCaseAdminIsTreatedAsOrdinaryUser() {
        login("user-1", "ADMIN");
        when(runMapper.selectPage(any(IPage.class), any())).thenReturn(new Page<>());

        service.pageRuns(new RagTraceRunPageRequest());

        ArgumentCaptor<LambdaQueryWrapper> wrapper = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(runMapper).selectPage(any(IPage.class), wrapper.capture());
        assertTrue(wrapper.getValue().getSqlSegment().contains("user_id"));
        assertTrue(wrapper.getValue().getParamNameValuePairs().containsValue("user-1"));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void inaccessibleDetailAndNodesDoNotReadNodeRows() {
        login("user-1", "user");
        when(runMapper.selectOne(any())).thenReturn(null);

        assertNull(service.detail("other-trace"));
        assertTrue(service.listNodes("other-trace").isEmpty());

        ArgumentCaptor<LambdaQueryWrapper> wrapper = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(runMapper, org.mockito.Mockito.times(2)).selectOne(wrapper.capture());
        for (LambdaQueryWrapper<?> value : wrapper.getAllValues()) {
            assertTrue(value.getSqlSegment().contains("user_id"));
            assertTrue(value.getParamNameValuePairs().containsValue("user-1"));
            assertTrue(value.getParamNameValuePairs().containsValue("other-trace"));
        }
        verify(nodeMapper, never()).selectList(any());
    }

    @Test
    void adminCanReadNodesAndReceivesSanitizedPayload() {
        login("admin-1", "admin");
        when(runMapper.selectOne(any())).thenReturn(RagTraceRunDO.builder()
                .traceId("trace-1")
                .userId("user-2")
                .build());
        when(nodeMapper.selectList(any())).thenReturn(List.of(RagTraceNodeDO.builder()
                .traceId("trace-1")
                .nodeId("node-1")
                .extraData("{\"toolId\":\"weather_query\"}")
                .build()));

        List<RagTraceNodeVO> nodes = service.listNodes("trace-1");

        assertEquals(1, nodes.size());
        assertEquals("{\"toolId\":\"weather_query\"}", nodes.get(0).getExtraData());
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void normalOwnerCanReadOwnNodesAndSanitizedPayload() {
        login("user-1", "user");
        when(runMapper.selectOne(any())).thenReturn(RagTraceRunDO.builder()
                .traceId("trace-1")
                .userId("user-1")
                .build());
        when(nodeMapper.selectList(any())).thenReturn(List.of(RagTraceNodeDO.builder()
                .traceId("trace-1")
                .nodeId("node-1")
                .extraData("{\"chunkId\":\"chunk-1\"}")
                .build()));

        List<RagTraceNodeVO> nodes = service.listNodes("trace-1");

        assertEquals("{\"chunkId\":\"chunk-1\"}", nodes.get(0).getExtraData());
        ArgumentCaptor<LambdaQueryWrapper> wrapper = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(runMapper).selectOne(wrapper.capture());
        assertTrue(wrapper.getValue().getSqlSegment().contains("user_id"));
        assertTrue(wrapper.getValue().getParamNameValuePairs().containsValue("user-1"));
    }

    @Test
    void missingContextFailsClosedBeforeDatabaseAccess() {
        assertThrows(ClientException.class, () -> service.pageRuns(new RagTraceRunPageRequest()));
        assertThrows(ClientException.class, () -> service.detail("trace-1"));
        assertThrows(ClientException.class, () -> service.listNodes("trace-1"));
        verify(runMapper, never()).selectPage(any(), any());
        verify(runMapper, never()).selectOne(any());
        verify(nodeMapper, never()).selectList(any());
    }

    @Test
    void missingUserIdAlsoFailsClosed() {
        login(null, "user");
        assertThrows(ClientException.class, () -> service.pageRuns(new RagTraceRunPageRequest()));
        verify(runMapper, never()).selectPage(any(), any());
    }

    private void login(String userId, String role) {
        UserContext.set(LoginUser.builder().userId(userId).username(userId).role(role).build());
    }
}
