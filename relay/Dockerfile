# The build context is the REPO ROOT (see relay/cloudbuild.yaml): the
# relay compiles the shared server core in ../shared, so the image
# build needs both directories. Paths below are root-relative.
FROM node:22-slim AS build
WORKDIR /app
COPY relay/package.json relay/package-lock.json ./relay/
RUN cd relay && npm ci
COPY shared ./shared
COPY relay/tsconfig.json ./relay/tsconfig.json
COPY relay/src ./relay/src
RUN cd relay && npm run build

FROM node:22-slim
WORKDIR /app
ENV NODE_ENV=production
COPY relay/package.json relay/package-lock.json ./relay/
RUN cd relay && npm ci --omit=dev
COPY --from=build /app/relay/lib ./relay/lib
WORKDIR /app/relay
CMD ["node", "lib/relay/src/index.js"]
