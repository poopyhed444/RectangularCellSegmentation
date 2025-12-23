# Fiji Plugin Workspace

This is a Fiji (ImageJ) plugin development workspace.

## Project Type
- **Type**: Fiji ImageJ Plugin
- **Language**: Java
- **Build Tool**: Maven

## Development Guidelines
- Follow ImageJ plugin best practices
- Use Maven for dependency management
- Implement plugins extending appropriate ImageJ interfaces (PlugIn, PlugInFilter, etc.)
- Test plugins in Fiji before deployment

## Build Instructions
- Use Maven to build: `mvn clean install`
- Output JAR will be in `target/` directory
- Copy JAR to Fiji's `plugins/` directory for testing
