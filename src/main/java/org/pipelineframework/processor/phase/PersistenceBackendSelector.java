/*
 * Copyright (c) 2023-2026 Mariano Barcia
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.pipelineframework.processor.phase;

import java.util.Locale;
import java.util.Map;
import javax.lang.model.util.Elements;

import org.pipelineframework.processor.PipelineCompilationContext;

/**
 * Determines which compile-time snapshot persistence adapter backends (SQL, document/MongoDB/DynamoDB,
 * or both) are active for a compilation unit (ADR-0100, ADR-0104, ADR-0105).
 *
 * <p>Resolution priority:</p>
 * <ol>
 *   <li>Explicit {@code -Apersistence.backend=sql|mongodb|dynamodb|document|all|none}</li>
 *   <li>Explicit {@code -Apersistence.provider.class=<fqcn|simpleName>}</li>
 *   <li>Auto-detection from built-in provider classes on the compile classpath</li>
 *   <li>Default to SQL when neither provider JAR is on the classpath (preserves ADR-0100 tests)</li>
 * </ol>
 */
final class PersistenceBackendSelector {

    static final String BACKEND_OPTION = "persistence.backend";
    static final String PROVIDER_CLASS_OPTION = "persistence.provider.class";

    static final String REACTIVE_SQL_PROVIDER_FQCN =
        "org.pipelineframework.plugin.persistence.provider.ReactiveSqlPersistenceProvider";
    static final String JDBC_SQL_PROVIDER_FQCN =
        "org.pipelineframework.plugin.persistence.provider.JdbcSqlPersistenceProvider";
    static final String MONGO_PROVIDER_FQCN =
        "org.pipelineframework.plugin.persistence.provider.MongoPersistenceProvider";
    static final String DYNAMODB_PROVIDER_FQCN =
        "org.pipelineframework.plugin.persistence.provider.DynamoDbPersistenceProvider";

    record Selection(boolean sqlEnabled, boolean documentEnabled) {
        static final Selection SQL = new Selection(true, false);
        static final Selection DOCUMENT = new Selection(false, true);
        static final Selection ALL = new Selection(true, true);
        static final Selection NONE = new Selection(false, false);
    }

    private PersistenceBackendSelector() {
    }

    static Selection resolve(PipelineCompilationContext ctx) {
        return resolve(ctx, false);
    }

    static Selection resolve(PipelineCompilationContext ctx, boolean reportDiagnostics) {
        if (ctx == null) {
            return Selection.SQL;
        }
        Map<String, String> options = ctx.getCompilerOptions() != null
            ? ctx.getCompilerOptions().asMap()
            : Map.of();

        String explicitBackend = options.get(BACKEND_OPTION);
        if (explicitBackend != null && !explicitBackend.isBlank()) {
            String normalized = explicitBackend.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "sql" -> Selection.SQL;
                case "mongodb", "mongo", "dynamodb", "dynamo", "document" -> Selection.DOCUMENT;
                case "all", "both" -> Selection.ALL;
                case "none" -> Selection.NONE;
                default -> {
                    if (reportDiagnostics && ctx.getCompilerDiagnostics() != null) {
                        ctx.getCompilerDiagnostics().error(
                            "Unknown -A" + BACKEND_OPTION + "='" + explicitBackend
                                + "'. Supported values are sql, mongodb, dynamodb, document, all, and none.");
                    }
                    yield Selection.NONE;
                }
            };
        }

        String providerClass = options.get(PROVIDER_CLASS_OPTION);
        if (providerClass != null && !providerClass.isBlank()) {
            String trimmed = providerClass.trim();
            if (MONGO_PROVIDER_FQCN.equals(trimmed)
                || "MongoPersistenceProvider".equals(trimmed)
                || DYNAMODB_PROVIDER_FQCN.equals(trimmed)
                || "DynamoDbPersistenceProvider".equals(trimmed)) {
                return Selection.DOCUMENT;
            }
            if (REACTIVE_SQL_PROVIDER_FQCN.equals(trimmed)
                || "ReactiveSqlPersistenceProvider".equals(trimmed)
                || JDBC_SQL_PROVIDER_FQCN.equals(trimmed)
                || "JdbcSqlPersistenceProvider".equals(trimmed)) {
                return Selection.SQL;
            }
            // Custom third-party PersistenceProvider: do not force SQL or document schema constraints.
            return Selection.NONE;
        }

        Elements elements = ctx.getProcessingEnv() != null ? ctx.getProcessingEnv().getElementUtils() : null;
        if (elements != null) {
            boolean hasDocument = elements.getTypeElement(MONGO_PROVIDER_FQCN) != null
                || elements.getTypeElement(DYNAMODB_PROVIDER_FQCN) != null;
            boolean hasSql = elements.getTypeElement(REACTIVE_SQL_PROVIDER_FQCN) != null
                || elements.getTypeElement(JDBC_SQL_PROVIDER_FQCN) != null;
            if (hasDocument && hasSql) {
                if (reportDiagnostics && ctx.getCompilerDiagnostics() != null) {
                    ctx.getCompilerDiagnostics().error(
                        "Both SQL and document (MongoDB/DynamoDB) persistence providers are present on the compile classpath. "
                            + "Set -A" + BACKEND_OPTION + "=sql|mongodb|dynamodb|document|all|none or -A"
                            + PROVIDER_CLASS_OPTION + "=<fqcn> explicitly.");
                }
                return Selection.NONE;
            }
            if (hasDocument) {
                return Selection.DOCUMENT;
            }
            if (hasSql) {
                return Selection.SQL;
            }
        }
        return Selection.SQL;
    }
}
