FROM node:24-bookworm-slim
WORKDIR /app
COPY *.mjs ./
RUN mkdir /data && chown node:node /data
ENV HOST=0.0.0.0 PORT=8080 DB_PATH=/data/members.sqlite
USER node
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s CMD node -e "fetch('http://127.0.0.1:'+process.env.PORT+'/ready').then(r=>process.exit(r.ok?0:1))"
CMD ["node","server.mjs"]
