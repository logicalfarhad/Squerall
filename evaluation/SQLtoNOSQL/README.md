# BSBM to NoSQL databases

Loads the SQL dumps of the BSBM data generator into the sources of the evaluation: offers into MongoDB, products into Cassandra, reviews into Parquet and people into CSV. Where to write them comes from the config file of Squerall.

```
mvn package
java -jar target/sqltonosql_2.12-1.0.0.jar [SQL dump] [Offer|Product|Review|Person] [config file]
```

See [load-data.sh](../scripts/load-data.sh) for how the Docker image uses it.
