#!/bin/bash
# Build the neo4j-spatial-functions plugin JAR using Docker
# (no local JDK required)
set -e

echo "Building neo4j-spatial-functions..."
docker build --platform linux/amd64 -f Dockerfile.build -t neo4j-spatial-functions-builder .

echo "Extracting JAR..."
CONTAINER_ID=$(docker create neo4j-spatial-functions-builder)
docker cp "$CONTAINER_ID:/build/target/neo4j-spatial-functions-1.0.0.jar" ./target/
docker rm "$CONTAINER_ID"

echo "Done: target/neo4j-spatial-functions-1.0.0.jar"
ls -la target/neo4j-spatial-functions-1.0.0.jar
