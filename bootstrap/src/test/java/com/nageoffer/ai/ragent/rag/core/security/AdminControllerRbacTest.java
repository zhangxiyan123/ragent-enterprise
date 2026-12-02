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

package com.nageoffer.ai.ragent.rag.core.security;

import cn.dev33.satoken.annotation.SaCheckRole;
import com.nageoffer.ai.ragent.admin.controller.DashboardController;
import com.nageoffer.ai.ragent.audit.controller.BizChangeLogController;
import com.nageoffer.ai.ragent.ingestion.controller.IngestionPipelineController;
import com.nageoffer.ai.ragent.ingestion.controller.IngestionTaskController;
import com.nageoffer.ai.ragent.knowledge.controller.KnowledgeBaseController;
import com.nageoffer.ai.ragent.knowledge.controller.KnowledgeChunkController;
import com.nageoffer.ai.ragent.knowledge.controller.KnowledgeDocumentController;
import com.nageoffer.ai.ragent.rag.controller.GraphController;
import com.nageoffer.ai.ragent.rag.controller.IntentTreeController;
import com.nageoffer.ai.ragent.rag.controller.QueryTermMappingController;
import com.nageoffer.ai.ragent.rag.controller.RAGSettingsController;
import com.nageoffer.ai.ragent.rag.controller.RagTraceController;
import com.nageoffer.ai.ragent.rag.controller.SampleQuestionController;
import com.nageoffer.ai.ragent.rag.eval.EvalController;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 校验所有后台管理 Controller 均已强制配置 admin 角色鉴权，防止普通用户越权访问管理接口；
 * 同时确保面向普通对话用户的公开接口（如欢迎页示例问题）不被误拦截。
 */
class AdminControllerRbacTest {

    @Test
    void allAdminControllersRequireAdminRole() {
        List<Class<?>> adminControllers = List.of(
                DashboardController.class,
                BizChangeLogController.class,
                IngestionPipelineController.class,
                IngestionTaskController.class,
                KnowledgeBaseController.class,
                KnowledgeDocumentController.class,
                KnowledgeChunkController.class,
                IntentTreeController.class,
                GraphController.class,
                RAGSettingsController.class,
                RagTraceController.class,
                QueryTermMappingController.class,
                EvalController.class
        );

        for (Class<?> controller : adminControllers) {
            SaCheckRole checkRole = controller.getAnnotation(SaCheckRole.class);
            assertNotNull(checkRole, () -> controller.getSimpleName() + " 缺少 @SaCheckRole(\"admin\") 注解");
            assertTrue(Arrays.asList(checkRole.value()).contains("admin"),
                    () -> controller.getSimpleName() + " 未要求 admin 角色");
        }
    }

    @Test
    void sampleQuestionControllerProtectsAdminCrudWhileKeepingChatWelcomeEndpointAccessible() throws NoSuchMethodException {
        Method publicWelcome = SampleQuestionController.class.getMethod("listSampleQuestions");
        assertNull(publicWelcome.getAnnotation(SaCheckRole.class),
                "普通用户欢迎页 /rag/sample-questions 不应被 admin 角色拦截");

        for (Method method : SampleQuestionController.class.getDeclaredMethods()) {
            if ("listSampleQuestions".equals(method.getName()) || method.isSynthetic()) {
                continue;
            }
            SaCheckRole checkRole = method.getAnnotation(SaCheckRole.class);
            assertNotNull(checkRole, () -> "SampleQuestionController#" + method.getName() + " 缺少 @SaCheckRole(\"admin\")");
            assertTrue(Arrays.asList(checkRole.value()).contains("admin"));
        }
    }
}
