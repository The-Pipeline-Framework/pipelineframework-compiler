/*
 * Copyright (c) 2026 Mariano Barcia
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

package org.pipelineframework.processor.renderer;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.squareup.javapoet.ClassName;
import com.squareup.javapoet.CodeBlock;
import org.pipelineframework.config.expression.PureExpr;
import org.pipelineframework.config.expression.PureExpr.*;
import org.pipelineframework.config.template.PipelineFieldNullability;
import org.pipelineframework.config.template.PipelineFieldPresence;
import org.pipelineframework.config.template.PipelineTemplateTypeDefinition;
import org.pipelineframework.config.template.PipelineTemplateTypeModel;
import org.pipelineframework.config.template.PipelineTemplateTypeReference;

/**
 * Shared JavaPoet expression emitter for validated {@link PureExpr} ASTs (ADR-0097).
 *
 * <p>Generates deterministic, reflection-free Java 21 expressions over canonical v3 domain
 * records, {@code CanonicalFieldValue<T>} tri-state carriers, sealed union variants, and exact
 * {@link BigDecimal} arithmetic.</p>
 */
final class PureExprJavaEmitter {

    private static final ClassName CANONICAL_FIELD_VALUE =
        ClassName.get("org.pipelineframework.type", "CanonicalFieldValue");

    record Emitted(CodeBlock code, String canonicalType, boolean carrier, boolean repeated) {
    }

    private final PipelineTemplateTypeModel typeModel;
    private final String domainPackage;

    PureExprJavaEmitter(PipelineTemplateTypeModel typeModel, String basePackage) {
        this.typeModel = Objects.requireNonNull(typeModel, "typeModel must not be null");
        String pkg = Objects.requireNonNull(basePackage, "basePackage must not be null").trim();
        this.domainPackage = pkg.isEmpty() ? "domain" : pkg + ".domain";
    }

    /**
     * Emits a Java expression evaluating {@code expr} under the provided parameter bindings.
     *
     * @param expr validated pure expression
     * @param paramTypes map of bound variable name to canonical type name
     * @return emitted JavaPoet code block
     */
    CodeBlock emit(PureExpr expr, Map<String, String> paramTypes) {
        return emitExpr(expr, paramTypes, Optional.empty()).code();
    }

    /**
     * Emits a Java expression whose value is coerced/wrapped into the expected canonical type.
     */
    CodeBlock emitAs(PureExpr expr, Map<String, String> paramTypes, String expectedCanonicalType) {
        return emitExpr(expr, paramTypes, Optional.of(expectedCanonicalType)).code();
    }

    /**
     * Resolves the generated or bound Java {@link ClassName} for a canonical v3 type name.
     */
    ClassName resolveJavaClass(String canonicalTypeName) {
        Optional<String> bound = typeModel.javaTypeBinding(canonicalTypeName);
        if (bound.isPresent()) {
            return ClassName.bestGuess(bound.orElseThrow());
        }
        return ClassName.get(domainPackage, canonicalTypeName);
    }

    private Emitted emitExpr(PureExpr expr, Map<String, String> env, Optional<String> expectedType) {
        return switch (expr) {
            case VarRef v -> {
                String canonical = resolveAlias(env.getOrDefault(v.name(), "string"));
                yield new Emitted(CodeBlock.of("$L", v.name()), canonical, false, false);
            }
            case FieldAccess f -> emitFieldAccess(f, env);
            case StringLit s -> new Emitted(CodeBlock.of("$S", s.value()), "string", false, false);
            case IntLit i -> {
                boolean wantInt32 = expectedType.filter("int32"::equals).isPresent();
                yield wantInt32
                    ? new Emitted(CodeBlock.of("$L", (int) i.value()), "int32", false, false)
                    : new Emitted(CodeBlock.of("$LL", i.value()), "int64", false, false);
            }
            case DecimalLit d -> new Emitted(
                CodeBlock.of("new $T($S)", BigDecimal.class, d.value().toPlainString()),
                "decimal", false, false);
            case BoolLit b -> new Emitted(CodeBlock.of("$L", b.value()), "bool", false, false);
            case NullLit ignored -> new Emitted(
                CodeBlock.of("$T.nullValue()", CANONICAL_FIELD_VALUE), "$null", true, false);
            case AbsentLit ignored -> new Emitted(
                CodeBlock.of("$T.absent()", CANONICAL_FIELD_VALUE), "$absent", true, false);
            case PresenceCheck p -> emitPresenceCheck(p, env);
            case Coalesce c -> emitCoalesce(c, env, expectedType);
            case UnaryOp u -> emitUnary(u, env);
            case BinaryOp b -> emitBinary(b, env);
            case DecimalDivide div -> emitDecimalDivide(div, env);
            case RecordConstruct r -> emitRecordConstruct(r, env);
            case UnionConstruct u -> emitUnionConstruct(u, env);
            case WrapperConstruct w -> emitWrapperConstruct(w, env);
            case WhenExpr w -> emitWhen(w, env, expectedType);
            case BuiltinCall c -> emitBuiltin(c, env);
        };
    }

    private Emitted emitFieldAccess(FieldAccess f, Map<String, String> env) {
        Emitted target = emitExpr(f.target(), env, Optional.empty());
        CodeBlock unwrappedTarget = target.carrier()
            ? CodeBlock.of("$L.asOptional().orElseThrow()", target.code())
            : target.code();
        String targetType = resolveAlias(target.canonicalType());
        Optional<PipelineTemplateTypeDefinition> defOpt = typeModel.definition(targetType);
        if (defOpt.isPresent() && defOpt.orElseThrow() instanceof PipelineTemplateTypeDefinition.WrapperType wrapper
            && "value".equals(f.field())) {
            String inner = resolveTypeRefName(wrapper.wraps());
            return new Emitted(CodeBlock.of("$L.value()", unwrappedTarget), inner, false, false);
        }
        if (defOpt.isPresent() && defOpt.orElseThrow() instanceof PipelineTemplateTypeDefinition.RecordType record) {
            for (PipelineTemplateTypeDefinition.Field field : record.fields()) {
                if (field.name().equals(f.field())) {
                    boolean carrier = usesSemanticCarrier(field);
                    String fieldType = resolveTypeRefName(field.type());
                    return new Emitted(
                        CodeBlock.of("$L.$L()", unwrappedTarget, f.field()),
                        fieldType,
                        carrier,
                        field.repeated());
                }
            }
        }
        return new Emitted(CodeBlock.of("$L.$L()", unwrappedTarget, f.field()), "string", false, false);
    }

    private Emitted emitPresenceCheck(PresenceCheck p, Map<String, String> env) {
        Emitted target = emitExpr(p.target(), env, Optional.empty());
        if (target.carrier()) {
            CodeBlock code = switch (p.kind()) {
                case PRESENT -> CodeBlock.of("($L instanceof $T.Value<?>)", target.code(), CANONICAL_FIELD_VALUE);
                case ABSENT -> CodeBlock.of("$L.isAbsent()", target.code());
                case IS_NULL -> CodeBlock.of("$L.isNull()", target.code());
            };
            return new Emitted(code, "bool", false, false);
        }
        CodeBlock code = switch (p.kind()) {
            case PRESENT -> CodeBlock.of("($L != null)", target.code());
            case ABSENT -> CodeBlock.of("false");
            case IS_NULL -> CodeBlock.of("($L == null)", target.code());
        };
        return new Emitted(code, "bool", false, false);
    }

    private Emitted emitCoalesce(Coalesce c, Map<String, String> env, Optional<String> expectedType) {
        Emitted primary = emitExpr(c.primary(), env, expectedType);
        Emitted fallback = emitExpr(c.fallback(), env,
            expectedType.or(() -> Optional.of(primary.canonicalType())));
        if (primary.carrier()) {
            CodeBlock fbCode = fallback.carrier()
                ? CodeBlock.of("$L.asOptional().orElseThrow()", fallback.code())
                : coerceNumeric(fallback, primary.canonicalType());
            return new Emitted(
                CodeBlock.of("$L.asOptional().orElseGet(() -> $L)", primary.code(), fbCode),
                primary.canonicalType().startsWith("$") ? fallback.canonicalType() : primary.canonicalType(),
                false,
                fallback.repeated());
        }
        return new Emitted(
            CodeBlock.of("($L != null ? $L : $L)", primary.code(), primary.code(), fallback.code()),
            primary.canonicalType(),
            false,
            primary.repeated());
    }

    private Emitted emitUnary(UnaryOp u, Map<String, String> env) {
        Emitted op = unwrapIfCarrier(emitExpr(u.operand(), env, Optional.empty()));
        return switch (u.op()) {
            case NOT -> new Emitted(CodeBlock.of("(!$L)", op.code()), "bool", false, false);
            case NEGATE -> "decimal".equals(op.canonicalType())
                ? new Emitted(CodeBlock.of("$L.negate()", op.code()), "decimal", false, false)
                : new Emitted(CodeBlock.of("(-($L))", op.code()), op.canonicalType(), false, false);
        };
    }

    private Emitted emitBinary(BinaryOp b, Map<String, String> env) {
        Emitted left = unwrapIfCarrier(emitExpr(b.left(), env, Optional.empty()));
        Emitted right = unwrapIfCarrier(emitExpr(b.right(), env, Optional.empty()));
        boolean isDecimal = "decimal".equals(left.canonicalType()) || "decimal".equals(right.canonicalType());
        return switch (b.op()) {
            case AND -> new Emitted(CodeBlock.of("($L && $L)", left.code(), right.code()), "bool", false, false);
            case OR -> new Emitted(CodeBlock.of("($L || $L)", left.code(), right.code()), "bool", false, false);
            case EQ -> isDecimal
                ? new Emitted(CodeBlock.of("($L.compareTo($L) == 0)", toBigDecimal(left), toBigDecimal(right)), "bool", false, false)
                : new Emitted(CodeBlock.of("$T.equals($L, $L)", Objects.class, left.code(), right.code()), "bool", false, false);
            case NEQ -> isDecimal
                ? new Emitted(CodeBlock.of("($L.compareTo($L) != 0)", toBigDecimal(left), toBigDecimal(right)), "bool", false, false)
                : new Emitted(CodeBlock.of("(!$T.equals($L, $L))", Objects.class, left.code(), right.code()), "bool", false, false);
            case LT, LTE, GT, GTE -> {
                String cmpOp = switch (b.op()) {
                    case LT -> "<";
                    case LTE -> "<=";
                    case GT -> ">";
                    default -> ">=";
                };
                if (isDecimal) {
                    yield new Emitted(CodeBlock.of("($L.compareTo($L) $L 0)", toBigDecimal(left), toBigDecimal(right), cmpOp), "bool", false, false);
                }
                if ("string".equals(left.canonicalType())) {
                    yield new Emitted(CodeBlock.of("($L.compareTo($L) $L 0)", left.code(), right.code(), cmpOp), "bool", false, false);
                }
                yield new Emitted(CodeBlock.of("($L $L $L)", left.code(), cmpOp, right.code()), "bool", false, false);
            }
            case ADD, SUB, MUL -> {
                if (isDecimal) {
                    String method = switch (b.op()) {
                        case ADD -> "add";
                        case SUB -> "subtract";
                        default -> "multiply";
                    };
                    yield new Emitted(CodeBlock.of("$L.$L($L)", toBigDecimal(left), method, toBigDecimal(right)), "decimal", false, false);
                }
                String op = switch (b.op()) {
                    case ADD -> "+";
                    case SUB -> "-";
                    default -> "*";
                };
                String resType = ("int64".equals(left.canonicalType()) || "int64".equals(right.canonicalType()))
                    ? "int64" : left.canonicalType();
                yield new Emitted(CodeBlock.of("($L $L $L)", left.code(), op, right.code()), resType, false, false);
            }
        };
    }

    private Emitted emitDecimalDivide(DecimalDivide div, Map<String, String> env) {
        Emitted num = unwrapIfCarrier(emitExpr(div.numerator(), env, Optional.of("decimal")));
        Emitted den = unwrapIfCarrier(emitExpr(div.denominator(), env, Optional.of("decimal")));
        return new Emitted(
            CodeBlock.of("$L.divide($L, $L, $T.$L)",
                toBigDecimal(num), toBigDecimal(den), div.scale(), RoundingMode.class, div.roundingMode().name()),
            "decimal", false, false);
    }

    private Emitted emitRecordConstruct(RecordConstruct r, Map<String, String> env) {
        ClassName recordClass = resolveJavaClass(r.typeName());
        Optional<PipelineTemplateTypeDefinition> defOpt = typeModel.definition(resolveAlias(r.typeName()));
        List<CodeBlock> args = new ArrayList<>();
        if (defOpt.isPresent() && defOpt.orElseThrow() instanceof PipelineTemplateTypeDefinition.RecordType record) {
            for (PipelineTemplateTypeDefinition.Field field : record.fields()) {
                PureExpr fieldExpr = r.fields().get(field.name());
                String fieldType = resolveTypeRefName(field.type());
                if (fieldExpr == null) {
                    if (field.repeated()) {
                        args.add(CodeBlock.of("$T.of()", List.class));
                    } else if (usesSemanticCarrier(field)) {
                        args.add(CodeBlock.of("$T.absent()", CANONICAL_FIELD_VALUE));
                    } else {
                        throw new IllegalStateException(
                            "Missing required field '" + field.name() + "' for record '" + r.typeName() + "'");
                    }
                    continue;
                }
                Emitted emitted = emitExpr(fieldExpr, env, Optional.of(fieldType));
                if (usesSemanticCarrier(field)) {
                    if (emitted.carrier()) {
                        args.add(emitted.code());
                    } else {
                        args.add(CodeBlock.of("$T.of($L)", CANONICAL_FIELD_VALUE, coerceNumeric(emitted, fieldType)));
                    }
                } else {
                    Emitted concrete = unwrapIfCarrier(emitted);
                    args.add(coerceNumeric(concrete, fieldType));
                }
            }
        } else {
            for (PureExpr fieldExpr : r.fields().values()) {
                args.add(unwrapIfCarrier(emitExpr(fieldExpr, env, Optional.empty())).code());
            }
        }
        CodeBlock.Builder builder = CodeBlock.builder().add("new $T(", recordClass);
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) {
                builder.add(", ");
            }
            builder.add(args.get(i));
        }
        builder.add(")");
        return new Emitted(builder.build(), r.typeName(), false, false);
    }

    private Emitted emitUnionConstruct(UnionConstruct u, Map<String, String> env) {
        ClassName unionClass = resolveJavaClass(u.unionTypeName());
        ClassName variantClass = unionClass.nestedClass(javaVariantTypeName(u.discriminator()));
        String payloadType = null;
        Optional<PipelineTemplateTypeDefinition> defOpt = typeModel.definition(resolveAlias(u.unionTypeName()));
        if (defOpt.isPresent() && defOpt.orElseThrow() instanceof PipelineTemplateTypeDefinition.UnionType union) {
            PipelineTemplateTypeDefinition.Variant variant = union.variants().get(u.discriminator());
            if (variant != null) {
                payloadType = resolveTypeRefName(variant.payload());
            }
        }
        Emitted payload = unwrapIfCarrier(emitExpr(u.value(), env, Optional.ofNullable(payloadType)));
        return new Emitted(CodeBlock.of("new $T($L)", variantClass, payload.code()), u.unionTypeName(), false, false);
    }

    private Emitted emitWrapperConstruct(WrapperConstruct w, Map<String, String> env) {
        ClassName wrapperClass = resolveJavaClass(w.wrapperTypeName());
        Emitted inner = unwrapIfCarrier(emitExpr(w.value(), env, Optional.empty()));
        return new Emitted(CodeBlock.of("new $T($L)", wrapperClass, inner.code()), w.wrapperTypeName(), false, false);
    }

    private Emitted emitWhen(WhenExpr w, Map<String, String> env, Optional<String> expectedType) {
        Emitted acc = emitExpr(w.otherwise(), env, expectedType);
        String resultType = expectedType.orElse(acc.canonicalType());
        for (int i = w.branches().size() - 1; i >= 0; i--) {
            WhenBranch branch = w.branches().get(i);
            Emitted cond = unwrapIfCarrier(emitExpr(branch.condition(), env, Optional.of("bool")));
            Emitted res = emitExpr(branch.result(), env, expectedType);
            CodeBlock thenCode = res.code();
            CodeBlock elseCode = acc.code();
            if (expectedType.isPresent() && typeModel.definition(resolveAlias(expectedType.orElseThrow()))
                .filter(PipelineTemplateTypeDefinition.UnionType.class::isInstance).isPresent()) {
                ClassName unionType = resolveJavaClass(expectedType.orElseThrow());
                thenCode = CodeBlock.of("(($T) $L)", unionType, thenCode);
                elseCode = CodeBlock.of("(($T) $L)", unionType, elseCode);
            }
            acc = new Emitted(
                CodeBlock.of("($L ? $L : $L)", cond.code(), thenCode, elseCode),
                resultType,
                res.carrier() || acc.carrier(),
                res.repeated());
        }
        return acc;
    }

    private Emitted emitBuiltin(BuiltinCall c, Map<String, String> env) {
        List<Emitted> args = c.args().stream()
            .map(arg -> unwrapIfCarrier(emitExpr(arg, env, Optional.empty())))
            .toList();
        return switch (c.builtin()) {
            case LEN -> args.get(0).repeated()
                ? new Emitted(CodeBlock.of("$L.size()", args.get(0).code()), "int32", false, false)
                : new Emitted(CodeBlock.of("$L.length()", args.get(0).code()), "int32", false, false);
            case IS_EMPTY -> new Emitted(CodeBlock.of("$L.isEmpty()", args.get(0).code()), "bool", false, false);
            case CONCAT -> {
                CodeBlock.Builder sb = CodeBlock.builder().add("(");
                for (int i = 0; i < args.size(); i++) {
                    if (i > 0) {
                        sb.add(" + ");
                    }
                    sb.add("$T.valueOf($L)", String.class, args.get(i).code());
                }
                sb.add(")");
                yield new Emitted(sb.build(), "string", false, false);
            }
            case CONTAINS -> new Emitted(
                CodeBlock.of("$L.contains($L)", args.get(0).code(), args.get(1).code()), "bool", false, false);
            case TRIM -> new Emitted(CodeBlock.of("$L.trim()", args.get(0).code()), "string", false, false);
            case LOWER -> new Emitted(CodeBlock.of("$L.toLowerCase($T.ROOT)", args.get(0).code(), Locale.class), "string", false, false);
            case UPPER -> new Emitted(CodeBlock.of("$L.toUpperCase($T.ROOT)", args.get(0).code(), Locale.class), "string", false, false);
            case ABS -> "decimal".equals(args.get(0).canonicalType())
                ? new Emitted(CodeBlock.of("$L.abs()", args.get(0).code()), "decimal", false, false)
                : new Emitted(CodeBlock.of("$T.abs($L)", Math.class, args.get(0).code()), args.get(0).canonicalType(), false, false);
            case MIN, MAX -> {
                String fn = c.builtin() == Builtin.MIN ? "min" : "max";
                boolean dec = "decimal".equals(args.get(0).canonicalType()) || "decimal".equals(args.get(1).canonicalType());
                yield dec
                    ? new Emitted(CodeBlock.of("$L.$L($L)", toBigDecimal(args.get(0)), fn, toBigDecimal(args.get(1))), "decimal", false, false)
                    : new Emitted(CodeBlock.of("$T.$L($L, $L)", Math.class, fn, args.get(0).code(), args.get(1).code()), args.get(0).canonicalType(), false, false);
            }
            case TO_STRING -> "decimal".equals(args.get(0).canonicalType())
                ? new Emitted(CodeBlock.of("$L.toPlainString()", args.get(0).code()), "string", false, false)
                : new Emitted(CodeBlock.of("$T.valueOf($L)", String.class, args.get(0).code()), "string", false, false);
        };
    }

    private Emitted unwrapIfCarrier(Emitted e) {
        if (!e.carrier()) {
            return e;
        }
        return new Emitted(CodeBlock.of("$L.asOptional().orElseThrow()", e.code()), e.canonicalType(), false, e.repeated());
    }

    private CodeBlock toBigDecimal(Emitted e) {
        if ("decimal".equals(e.canonicalType())) {
            return e.code();
        }
        return CodeBlock.of("$T.valueOf($L)", BigDecimal.class, e.code());
    }

    private CodeBlock coerceNumeric(Emitted e, String targetCanonicalType) {
        String target = resolveAlias(targetCanonicalType);
        if ("decimal".equals(target) && !"decimal".equals(e.canonicalType())) {
            return CodeBlock.of("$T.valueOf($L)", BigDecimal.class, e.code());
        }
        if ("int32".equals(target) && "int64".equals(e.canonicalType())) {
            return CodeBlock.of("$T.toIntExact($L)", Math.class, e.code());
        }
        if ("int64".equals(target) && "int32".equals(e.canonicalType())) {
            return CodeBlock.of("((long) ($L))", e.code());
        }
        return e.code();
    }

    private boolean usesSemanticCarrier(PipelineTemplateTypeDefinition.Field field) {
        return !field.repeated()
            && (field.presence() == PipelineFieldPresence.OPTIONAL
                || field.nullability() == PipelineFieldNullability.NULLABLE);
    }

    private String resolveAlias(String typeName) {
        if (typeName == null) {
            return "";
        }
        PipelineTemplateTypeReference resolved = typeModel.resolveAliases(
            new PipelineTemplateTypeReference.Named(typeName));
        if (resolved instanceof PipelineTemplateTypeReference.Named n) {
            return n.name();
        }
        if (resolved instanceof PipelineTemplateTypeReference.Scalar s) {
            return s.name();
        }
        return typeName;
    }

    private String resolveTypeRefName(PipelineTemplateTypeReference ref) {
        PipelineTemplateTypeReference resolved = typeModel.resolveAliases(ref);
        if (resolved instanceof PipelineTemplateTypeReference.Named n) {
            return n.name();
        }
        if (resolved instanceof PipelineTemplateTypeReference.Scalar s) {
            return s.name();
        }
        return ref.toString();
    }

    static String javaVariantTypeName(String discriminator) {
        String[] parts = discriminator.split("[^A-Za-z0-9]+");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (!part.isEmpty()) {
                sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
            }
        }
        return sb.toString();
    }
}
