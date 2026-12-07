# Food photo feed

Live at `https://pritamnb.github.io/photos/` once configured. See [DESIGN.md](DESIGN.md) for the design and costs.

```
photos/
├── index.html          feed (what friends see)
├── upload.html         upload page (for you)
├── config.js           bucket + signer URLs (fill in after deploy)
├── style.css
└── infra/template.yaml CloudFormation: S3 bucket + Lambda Function URL
```

## Deploy (about 5 minutes, one time)

Requires the AWS CLI, logged in to your account.

```bash
aws cloudformation deploy \
  --region eu-west-2 \
  --stack-name food-photos \
  --template-file photos/infra/template.yaml \
  --capabilities CAPABILITY_IAM \
  --parameter-overrides UploadKey='pick-a-long-secret-phrase'

aws cloudformation describe-stacks --region eu-west-2 --stack-name food-photos \
  --query "Stacks[0].Outputs" --output table
```

Copy the two outputs into `photos/config.js` (`BucketBaseUrl` → `bucketUrl`, `SignerUrl` → `signerUrl`), commit, and push to the branch GitHub Pages serves.

## Use

- **Upload:** open `/photos/upload.html` on your phone, enter the upload key once, then tap to take or choose photos. Tip: "Add to Home Screen" for one-tap access.
- **Share:** send friends `https://pritamnb.github.io/photos/`.
- **Delete a photo:** S3 console → bucket → `photos/` → delete.
- **Change the upload key:** redeploy with a new `UploadKey`.

## Tear down

Empty the bucket, then run `aws cloudformation delete-stack --stack-name food-photos --region eu-west-2`.
