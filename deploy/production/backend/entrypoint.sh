#!/bin/sh
set -eu

# The AWS SDK resolves credentials separately from Spring's config tree.
access=/run/secrets/AWS_ACCESS_KEY_ID
secret=/run/secrets/AWS_SECRET_ACCESS_KEY
if [ -e "$access" ] || [ -e "$secret" ]; then
    AWS_ACCESS_KEY_ID=$(cat "$access")
    AWS_SECRET_ACCESS_KEY=$(cat "$secret")
    : "${AWS_ACCESS_KEY_ID:?empty RustFS access key}" "${AWS_SECRET_ACCESS_KEY:?empty RustFS secret key}"
    export AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY
fi
exec java -jar /app/app.jar "$@"
