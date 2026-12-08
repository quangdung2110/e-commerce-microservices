const { resolve } = require('node:path');
const { Parser, fromFile } = require('@asyncapi/parser');
const { AvroSchemaParser } = require('@asyncapi/avro-schema-parser');
const { OpenAPISchemaParser } = require('@asyncapi/openapi-schema-parser');
const { ProtoBuffSchemaParser } = require('@asyncapi/protobuf-schema-parser');
const { RamlDTSchemaParser } = require('@asyncapi/raml-dt-schema-parser');

async function validate(files) {
  const parser = new Parser();
  for (const schemaParser of [AvroSchemaParser, OpenAPISchemaParser, ProtoBuffSchemaParser, RamlDTSchemaParser]) {
    parser.registerSchemaParser(schemaParser());
  }

  for (const file of files) {
    const { document, diagnostics } = await fromFile(parser, resolve(file)).parse();
    for (const { severity, code, message } of diagnostics) {
      console.error(`${file}: ${severity === 0 ? 'error' : 'warning'} [${code}] ${message}`);
    }
    if (!document || diagnostics.some(({ severity }) => severity === 0)) {
      process.exitCode = 1;
    }
  }
}

const [command, ...files] = process.argv.slice(2);
if (command !== 'validate' || files.length === 0) {
  console.error('Usage: node asyncapi.cjs validate <file> ...');
  process.exitCode = 1;
} else {
  validate(files).catch((error) => {
    console.error(error.message);
    process.exitCode = 1;
  });
}
