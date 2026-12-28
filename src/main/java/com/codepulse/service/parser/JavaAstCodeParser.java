package com.codepulse.service.parser;

import com.codepulse.enums.SymbolType;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 基于 JavaParser 的 Java 深度 AST 结构化解析器（支持 Java 21 语法特性）。
 * <p>
 * 按类/接口/枚举/Record 与方法/构造器边界切分源码，精确提取注解、完整签名、
 * 1-based 起止行号（含 Javadoc 与注解）以及方法体内的调用符号列表；
 * 若遇到语法残缺文件则安全返回空结果交由通用切分器兜底，不阻断仓库整体索引。
 */
@Slf4j
@Component
public class JavaAstCodeParser {

    /**
     * 小型类型完整作为单个类切片的行数阈值。
     */
    private static final int SMALL_TYPE_MAX_LINES = 80;

    /**
     * 大型类概览切片（类声明 + 字段区域）的最大行数上限。
     */
    private static final int TYPE_HEADER_MAX_LINES = 120;

    /**
     * 超长方法触发滑动窗口拆分的阈值行数。
     */
    private static final int MAX_METHOD_LINES = 180;

    /**
     * 超长方法拆分窗口大小与重叠行数。
     */
    private static final int METHOD_WINDOW_LINES = 150;
    private static final int METHOD_WINDOW_OVERLAP = 15;

    /**
     * 单个方法最多提取的调用符号数上限。
     */
    private static final int MAX_CALLED_SYMBOLS = 64;

    /**
     * 对单个 Java 源文件执行深度 AST 解析并产出结构化代码切片。
     *
     * @param filePath   仓库内 POSIX 相对文件路径
     * @param sourceCode Java 源码全文
     * @return 解析产出的切片清单；若语法解析失败或不含类型声明则返回 {@link Optional#empty()} 以触发兜底切分
     */
    public Optional<List<ParsedCodeChunk>> parse(String filePath, String sourceCode) {
        if (sourceCode == null || sourceCode.isBlank()) {
            return Optional.of(List.of());
        }
        List<String> lines = splitLines(sourceCode);
        ParserConfiguration config = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setAttributeComments(true);
        JavaParser parser = new JavaParser(config);

        ParseResult<CompilationUnit> result;
        try {
            result = parser.parse(sourceCode);
        } catch (Exception ex) {
            log.warn("JavaParser 解析异常，将回退通用切片: file={}, reason={}", filePath, ex.getMessage());
            return Optional.empty();
        }

        if (!result.isSuccessful() || result.getResult().isEmpty()) {
            log.warn("JavaParser 语法解析未完全成功，将回退通用切片: file={}, problems={}",
                    filePath, result.getProblems().size());
            return Optional.empty();
        }

        CompilationUnit cu = result.getResult().get();
        if (cu.getTypes().isEmpty()) {
            return Optional.empty();
        }

        String packageName = cu.getPackageDeclaration()
                .map(pd -> pd.getNameAsString().trim())
                .orElse("");

        List<ParsedCodeChunk> chunks = new ArrayList<>();
        for (TypeDeclaration<?> type : cu.getTypes()) {
            extractType(filePath, lines, packageName, "", type, chunks);
        }
        return Optional.of(chunks);
    }

    private void extractType(String filePath,
                             List<String> lines,
                             String packageName,
                             String enclosingSimpleName,
                             TypeDeclaration<?> type,
                             List<ParsedCodeChunk> out) {
        String simpleName = type.getNameAsString();
        String chainedName = enclosingSimpleName.isEmpty() ? simpleName : enclosingSimpleName + "." + simpleName;
        String qualifiedTypeName = packageName.isEmpty() ? chainedName : packageName + "." + chainedName;

        SymbolType symbolType = resolveTypeSymbol(type);
        List<String> typeAnnotations = extractAnnotations(type);
        String typeSignature = buildTypeSignature(type);

        int typeStart = resolveStartLine(type, lines.size());
        int typeEnd = resolveEndLine(type, lines.size());

        List<ConstructorDeclaration> constructors = new ArrayList<>();
        List<MethodDeclaration> methods = new ArrayList<>();
        List<TypeDeclaration<?>> nestedTypes = new ArrayList<>();
        int earliestMemberLine = Integer.MAX_VALUE;

        for (BodyDeclaration<?> member : type.getMembers()) {
            if (member instanceof ConstructorDeclaration ctor) {
                constructors.add(ctor);
                earliestMemberLine = Math.min(earliestMemberLine, resolveStartLine(ctor, lines.size()));
            } else if (member instanceof MethodDeclaration method) {
                methods.add(method);
                earliestMemberLine = Math.min(earliestMemberLine, resolveStartLine(method, lines.size()));
            } else if (member instanceof TypeDeclaration<?> nested) {
                nestedTypes.add(nested);
                earliestMemberLine = Math.min(earliestMemberLine, resolveStartLine(nested, lines.size()));
            }
        }

        int totalTypeLines = typeEnd - typeStart + 1;
        int headerEnd;
        if ((constructors.isEmpty() && methods.isEmpty() && nestedTypes.isEmpty())
                || totalTypeLines <= SMALL_TYPE_MAX_LINES) {
            headerEnd = Math.min(typeEnd, typeStart + TYPE_HEADER_MAX_LINES - 1);
        } else if (earliestMemberLine > typeStart && earliestMemberLine <= typeEnd) {
            headerEnd = Math.min(earliestMemberLine - 1, typeStart + TYPE_HEADER_MAX_LINES - 1);
        } else {
            headerEnd = Math.min(typeEnd, typeStart + TYPE_HEADER_MAX_LINES - 1);
        }

        String headerContent = sliceLines(lines, typeStart, headerEnd);
        out.add(new ParsedCodeChunk(
                filePath,
                "java",
                symbolType,
                simpleName,
                qualifiedTypeName,
                typeSignature,
                typeAnnotations,
                List.of(),
                typeStart,
                headerEnd,
                headerContent
        ));

        for (ConstructorDeclaration ctor : constructors) {
            extractCallable(
                    filePath,
                    lines,
                    SymbolType.CONSTRUCTOR,
                    ctor.getNameAsString(),
                    qualifiedTypeName + "#" + ctor.getNameAsString() + "(" + formatParamTypes(ctor.getParameters()) + ")",
                    buildConstructorSignature(ctor),
                    extractAnnotations(ctor),
                    extractCalledSymbols(ctor),
                    resolveStartLine(ctor, lines.size()),
                    resolveEndLine(ctor, lines.size()),
                    out
            );
        }

        for (MethodDeclaration method : methods) {
            extractCallable(
                    filePath,
                    lines,
                    SymbolType.METHOD,
                    method.getNameAsString(),
                    qualifiedTypeName + "#" + method.getNameAsString() + "(" + formatParamTypes(method.getParameters()) + ")",
                    buildMethodSignature(method),
                    extractAnnotations(method),
                    extractCalledSymbols(method),
                    resolveStartLine(method, lines.size()),
                    resolveEndLine(method, lines.size()),
                    out
            );
        }

        for (TypeDeclaration<?> nested : nestedTypes) {
            extractType(filePath, lines, packageName, chainedName, nested, out);
        }
    }

    private void extractCallable(String filePath,
                                 List<String> lines,
                                 SymbolType symbolType,
                                 String symbolName,
                                 String qualifiedName,
                                 String signature,
                                 List<String> annotations,
                                 List<String> calledSymbols,
                                 int startLine,
                                 int endLine,
                                 List<ParsedCodeChunk> out) {
        int lineCount = endLine - startLine + 1;
        if (lineCount <= MAX_METHOD_LINES) {
            out.add(new ParsedCodeChunk(
                    filePath,
                    "java",
                    symbolType,
                    symbolName,
                    qualifiedName,
                    signature,
                    annotations,
                    calledSymbols,
                    startLine,
                    endLine,
                    sliceLines(lines, startLine, endLine)
            ));
            return;
        }

        int cursor = startLine;
        while (cursor <= endLine) {
            int winEnd = Math.min(endLine, cursor + METHOD_WINDOW_LINES - 1);
            out.add(new ParsedCodeChunk(
                    filePath,
                    "java",
                    symbolType,
                    symbolName,
                    qualifiedName,
                    signature,
                    annotations,
                    calledSymbols,
                    cursor,
                    winEnd,
                    sliceLines(lines, cursor, winEnd)
            ));
            if (winEnd >= endLine) {
                break;
            }
            cursor = Math.max(cursor + 1, winEnd - METHOD_WINDOW_OVERLAP + 1);
        }
    }

    private SymbolType resolveTypeSymbol(TypeDeclaration<?> type) {
        if (type instanceof ClassOrInterfaceDeclaration cid) {
            return cid.isInterface() ? SymbolType.INTERFACE : SymbolType.CLASS;
        }
        if (type instanceof EnumDeclaration) {
            return SymbolType.ENUM;
        }
        if (type instanceof RecordDeclaration) {
            return SymbolType.RECORD;
        }
        return SymbolType.CLASS;
    }

    private List<String> extractAnnotations(NodeWithAnnotations<?> node) {
        List<String> list = new ArrayList<>();
        for (AnnotationExpr ann : node.getAnnotations()) {
            String text = normalizeSingleLine(ann.toString());
            if (text.length() > 160) {
                text = text.substring(0, 160) + "...";
            }
            list.add(text);
        }
        return list;
    }

    private List<String> extractCalledSymbols(Node bodyOwner) {
        Set<String> calls = new LinkedHashSet<>();
        bodyOwner.findAll(MethodCallExpr.class).forEach(call -> {
            if (calls.size() >= MAX_CALLED_SYMBOLS) {
                return;
            }
            String methodName = call.getNameAsString();
            Optional<Expression> scopeOpt = call.getScope();
            if (scopeOpt.isEmpty()) {
                calls.add(methodName);
                return;
            }
            Expression scope = scopeOpt.get();
            if (scope instanceof ThisExpr) {
                calls.add(methodName);
            } else if (scope instanceof NameExpr nameExpr) {
                calls.add(nameExpr.getNameAsString() + "." + methodName);
            } else if (scope instanceof FieldAccessExpr fieldAccess) {
                String qualifier = normalizeSingleLine(fieldAccess.toString());
                if (qualifier.startsWith("this.")) {
                    qualifier = qualifier.substring(5);
                }
                if (qualifier.length() <= 60) {
                    calls.add(qualifier + "." + methodName);
                } else {
                    calls.add(methodName);
                }
            } else {
                calls.add(methodName);
            }
        });
        return new ArrayList<>(calls);
    }

    private String buildTypeSignature(TypeDeclaration<?> type) {
        String modifiers = formatModifiers(type.getModifiers());
        StringBuilder sb = new StringBuilder();
        if (!modifiers.isEmpty()) {
            sb.append(modifiers).append(' ');
        }
        if (type instanceof ClassOrInterfaceDeclaration cid) {
            sb.append(cid.isInterface() ? "interface " : "class ").append(cid.getNameAsString());
            if (!cid.getTypeParameters().isEmpty()) {
                sb.append('<')
                        .append(cid.getTypeParameters().stream().map(Node::toString).collect(Collectors.joining(", ")))
                        .append('>');
            }
            if (!cid.getExtendedTypes().isEmpty()) {
                sb.append(" extends ")
                        .append(cid.getExtendedTypes().stream().map(Node::toString).collect(Collectors.joining(", ")));
            }
            if (!cid.getImplementedTypes().isEmpty()) {
                sb.append(" implements ")
                        .append(cid.getImplementedTypes().stream().map(Node::toString).collect(Collectors.joining(", ")));
            }
        } else if (type instanceof RecordDeclaration rec) {
            sb.append("record ").append(rec.getNameAsString())
                    .append('(')
                    .append(rec.getParameters().stream().map(Parameter::toString).collect(Collectors.joining(", ")))
                    .append(')');
            if (!rec.getImplementedTypes().isEmpty()) {
                sb.append(" implements ")
                        .append(rec.getImplementedTypes().stream().map(Node::toString).collect(Collectors.joining(", ")));
            }
        } else if (type instanceof EnumDeclaration en) {
            sb.append("enum ").append(en.getNameAsString());
            if (!en.getImplementedTypes().isEmpty()) {
                sb.append(" implements ")
                        .append(en.getImplementedTypes().stream().map(Node::toString).collect(Collectors.joining(", ")));
            }
        } else {
            sb.append(type.getNameAsString());
        }
        return truncateSignature(normalizeSingleLine(sb.toString()));
    }

    private String buildMethodSignature(MethodDeclaration method) {
        StringBuilder sb = new StringBuilder();
        String modifiers = formatModifiers(method.getModifiers());
        if (!modifiers.isEmpty()) {
            sb.append(modifiers).append(' ');
        }
        if (!method.getTypeParameters().isEmpty()) {
            sb.append('<')
                    .append(method.getTypeParameters().stream().map(Node::toString).collect(Collectors.joining(", ")))
                    .append("> ");
        }
        sb.append(method.getTypeAsString()).append(' ')
                .append(method.getNameAsString())
                .append('(')
                .append(method.getParameters().stream().map(Parameter::toString).collect(Collectors.joining(", ")))
                .append(')');
        if (!method.getThrownExceptions().isEmpty()) {
            sb.append(" throws ")
                    .append(method.getThrownExceptions().stream().map(Node::toString).collect(Collectors.joining(", ")));
        }
        return truncateSignature(normalizeSingleLine(sb.toString()));
    }

    private String buildConstructorSignature(ConstructorDeclaration ctor) {
        StringBuilder sb = new StringBuilder();
        String modifiers = formatModifiers(ctor.getModifiers());
        if (!modifiers.isEmpty()) {
            sb.append(modifiers).append(' ');
        }
        sb.append(ctor.getNameAsString())
                .append('(')
                .append(ctor.getParameters().stream().map(Parameter::toString).collect(Collectors.joining(", ")))
                .append(')');
        if (!ctor.getThrownExceptions().isEmpty()) {
            sb.append(" throws ")
                    .append(ctor.getThrownExceptions().stream().map(Node::toString).collect(Collectors.joining(", ")));
        }
        return truncateSignature(normalizeSingleLine(sb.toString()));
    }

    private String formatModifiers(NodeList<Modifier> modifiers) {
        return modifiers.stream()
                .map(m -> m.getKeyword().asString())
                .collect(Collectors.joining(" "));
    }

    private String formatParamTypes(NodeList<Parameter> parameters) {
        return parameters.stream()
                .map(p -> p.getTypeAsString() + (p.isVarArgs() ? "..." : ""))
                .collect(Collectors.joining(","));
    }

    private int resolveStartLine(Node node, int totalLines) {
        int line = node.getRange().map(r -> r.begin.line).orElse(1);
        Optional<Comment> comment = node.getComment();
        if (comment.isPresent()) {
            int commentStart = comment.get().getRange().map(r -> r.begin.line).orElse(line);
            line = Math.min(line, commentStart);
        }
        return clampLine(line, totalLines);
    }

    private int resolveEndLine(Node node, int totalLines) {
        int line = node.getRange().map(r -> r.end.line).orElse(totalLines);
        return clampLine(line, totalLines);
    }

    private int clampLine(int line, int totalLines) {
        if (totalLines <= 0) {
            return 1;
        }
        return Math.max(1, Math.min(line, totalLines));
    }

    private List<String> splitLines(String sourceCode) {
        String normalized = sourceCode.replace("\r\n", "\n").replace("\r", "\n");
        String[] raw = normalized.split("\n", -1);
        List<String> lines = new ArrayList<>(raw.length);
        for (String line : raw) {
            lines.add(line);
        }
        return lines;
    }

    private String sliceLines(List<String> lines, int startLine, int endLine) {
        if (lines.isEmpty()) {
            return "";
        }
        int from = Math.max(1, Math.min(startLine, lines.size()));
        int to = Math.max(from, Math.min(endLine, lines.size()));
        return String.join("\n", lines.subList(from - 1, to));
    }

    private String normalizeSingleLine(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private String truncateSignature(String sig) {
        return sig.length() <= 1000 ? sig : sig.substring(0, 997) + "...";
    }
}
