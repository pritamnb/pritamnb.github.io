// Fill these in from the CloudFormation stack outputs (see photos/README.md).
window.PHOTO_CONFIG = {
  bucketUrl: "https://YOUR-BUCKET.s3.eu-west-2.amazonaws.com",
  signerUrl: "https://YOUR-FUNCTION-ID.lambda-url.eu-west-2.on.aws/",
  pageSize: 24,
  // Photos are shrunk in the browser before upload: smaller files = cheaper
  // storage, cheaper transfer, faster loading for your friends.
  maxDimension: 1600,
  jpegQuality: 0.82,
};
