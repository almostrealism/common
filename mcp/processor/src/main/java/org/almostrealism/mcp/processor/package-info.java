/**
 * The annotation processor of the MCP server framework.
 *
 * <p>From one compile-time model of each tool's argument record, the processor derives the
 * tool's published input and output schemas, the shape the framework's binder interprets, the
 * factory that constructs the record, the server's tool registry, its manifest and its
 * documentation page. A declaration the schema cannot express fails compilation.</p>
 *
 * <p>This artifact is used only on the annotation processor path of modules that declare
 * tools. It depends on the JDK alone and is never a runtime dependency.</p>
 */
package org.almostrealism.mcp.processor;
