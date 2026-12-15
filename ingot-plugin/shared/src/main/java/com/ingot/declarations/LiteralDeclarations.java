package com.ingot.declarations;

import java.util.*;

import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.ast.stmt.*;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.syntax.Types;


/**
 * <p>只读取指定分组中的字面量声明，供环境输入和发布目录配置共用。</p>
 * @author jy
 * @since 1.0.0
 */
public final class LiteralDeclarations {
    private LiteralDeclarations() {}
    /** 本机位置只有 ingotLocal 一个分组；只解析字面量。 */
    public static Map<String, Object> local(String text) {
        return read("local.gradle", text, Set.of("ingotLocal"));
    }

    /** 环境文件允许的全部分组。连接、初始化和发布选项写在同一份 env.gradle。 */
    public static Set<String> environmentGroups() {
        var groups = new HashSet<String>();
        groups.add("ingotEnvironment");
        for (String group : List.of("nacos", "mysql", "redis", "minio", "overrides", "idea", "compose", "initialize", "fieldCrypto",
                "release", "release.platforms", "release.delivery"))
            groups.add("ingotEnvironment." + group);
        return groups;
    }

    private static IllegalArgumentException syntax(String file, int line) {
        return new IllegalArgumentException(file + " 第 " + Math.max(1, line)
                + " 行请按模板填写分组和字面量。字符串建议用单引号，不支持脚本、插值或重复字段。");
    }

    private static void fields(BlockStatement block, String file, String prefix, Map<String, Object> values, Set<String> groups, Set<String> allowed) {
        for (Statement statement : block.getStatements()) {
            int line = statement.getLineNumber();
            if (!(statement instanceof ExpressionStatement expr)) throw syntax(file, line);
            if (expr.getExpression() instanceof MethodCallExpression call && call.isImplicitThis()
                    && call.getArguments() instanceof TupleExpression args && args.getExpressions().size() == 1
                    && args.getExpression(0) instanceof ClosureExpression closure && !closure.isParameterSpecified()
                    && closure.getCode() instanceof BlockStatement body) {
                String name = call.getMethodAsString();
                String group = prefix + name;
                if (name == null || !allowed.contains(group) || !groups.add(group)) throw syntax(file, line);
                fields(body, file, group + ".", values, groups, allowed);
            } else if (!prefix.isEmpty() && expr.getExpression() instanceof BinaryExpression assignment
                    && assignment.getOperation().getType() == Types.ASSIGN
                    && assignment.getLeftExpression() instanceof VariableExpression variable) {
                Object value = literal(assignment.getRightExpression(), file, line);
                if (values.putIfAbsent(prefix + variable.getName(), value) != null) throw syntax(file, line);
            } else throw syntax(file, line);
        }
    }

    private static Object literal(Expression expression, String file, int line) {
        if (expression instanceof ConstantExpression constant && (constant.getValue() instanceof String
                || constant.getValue() instanceof Number || constant.getValue() instanceof Boolean))
            return constant.getValue();
        if (expression instanceof ListExpression list)
            return list.getExpressions().stream().map(item -> literal(item, file, line)).toList();
        throw syntax(file, line);
    }

    /** 解析指定的分组，返回以点分隔的字段及字面量。 */
    public static Map<String, Object> read(String file, String text, Set<String> allowed) {
        var values = new TreeMap<String, Object>();
        try {
            var source = SourceUnit.create(file, text.replaceFirst("^\uFEFF", ""));
            source.parse();
            source.completePhase();
            source.nextPhase();
            source.convert();
            var module = source.getAST();
            if (source.getErrorCollector().hasErrors() || module.hasPackage() || !module.getImports().isEmpty()
                    || !module.getStarImports().isEmpty() || !module.getStaticImports().isEmpty()
                    || !module.getStaticStarImports().isEmpty() || !module.getMethods().isEmpty()
                    || module.getClasses().size() != 1 || !module.getClasses().getFirst().isScript()) throw syntax(file, 1);
            fields(module.getStatementBlock(), file, "", values, new HashSet<>(), allowed);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            // Groovy 的原始诊断可能带有整行本机输入。
            throw new IllegalArgumentException(file + " 语法错误，请检查引号、反斜杠和括号");
        }
        return values;
    }
}
