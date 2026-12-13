CREATE DATABASE IF NOT EXISTS catalog;
CREATE DATABASE IF NOT EXISTS orders;
GRANT ALL PRIVILEGES ON catalog.* TO 'marketplace'@'%';
GRANT ALL PRIVILEGES ON orders.* TO 'marketplace'@'%';
