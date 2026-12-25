/**
 * The MCP server framework.
 *
 * <p>Tool code receives only the bound argument record and the caller. The protocol, the
 * transports, argument binding and authentication live in packages this module neither exports
 * nor opens, so a server module can neither name them at compile time nor reach them by
 * reflection. Only the API package, {@code org.almostrealism.mcp.api}, and the launch package,
 * {@code org.almostrealism.mcp.launch}, are to be exported; javac refuses to export a package
 * that holds no type, so each export is added with that package's first type.</p>
 */
module org.almostrealism.mcp {
	requires com.fasterxml.jackson.core;
	requires jdk.httpserver;
	requires java.net.http;
}
