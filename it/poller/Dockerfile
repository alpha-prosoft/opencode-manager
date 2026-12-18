# The reference scheduler: a Temporal worker that polls repositories for pull requests and starts one review
# run per pull request through the manager's automation API. It is not part of the manager.
FROM python:3.13-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY poller poller
USER 1000
CMD ["python", "-m", "poller"]
